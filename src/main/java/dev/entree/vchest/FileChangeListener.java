package dev.entree.vchest;

import org.bukkit.Bukkit;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.*;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.nio.file.StandardWatchEventKinds.*;

/**
 * Reports new contents of a file in the plugin folder. The file is watched and read on its own thread;
 * the listener is called on the main thread.
 */
public class FileChangeListener implements Closeable {
    /** Editors write a file in several steps, so it is only read after it was left alone for this long. */
    private static final long QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int MAX_READ_ATTEMPTS = 10;

    private final Path file;
    private final Consumer<String> listener;
    private final Plugin plugin;
    private final Logger logger;
    private final BukkitScheduler scheduler;
    private final WatchService watcher;
    private volatile boolean closed = false;
    private String lastText;

    private FileChangeListener(Path file, Consumer<String> listener, Plugin plugin, WatchService watcher) {
        this.file = file;
        this.listener = listener;
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.scheduler = Bukkit.getScheduler();
        this.watcher = watcher;
        try {
            lastText = read();
        } catch (IOException ex) {
            lastText = null; // Whatever can be read later is new.
        }
    }

    /** Like {@link #registerPrime}, but contents that are not valid YAML are logged and not reported. */
    public static Optional<Closeable> register(String filename, Consumer<YamlConfiguration> listener, Plugin plugin) {
        return registerPrime(filename, text -> {
            YamlConfiguration yaml = new YamlConfiguration();
            try {
                yaml.loadFromString(text);
            } catch (InvalidConfigurationException ex) {
                plugin.getLogger().log(Level.WARNING, ex, () -> filename + " is not valid YAML; the change is ignored");
                return;
            }
            listener.accept(yaml);
        }, plugin);
    }

    /** Closing the result stops the watching, and no listener call follows. */
    public static Optional<Closeable> registerPrime(String filename, Consumer<String> listener, Plugin plugin) {
        Path dir = plugin.getDataFolder().toPath();
        try {
            WatchService watcher = dir.getFileSystem().newWatchService();
            try {
                dir.register(watcher, ENTRY_CREATE, ENTRY_MODIFY);
                FileChangeListener result = new FileChangeListener(dir.resolve(filename), listener, plugin, watcher);
                Thread thread = new Thread(result::watch, "virtual-chest-watch-" + filename);
                thread.setDaemon(true);
                thread.start();
                return Optional.of(result);
            } catch (IOException | RuntimeException ex) {
                watcher.close();
                throw ex;
            }
        } catch (IOException ex) {
            plugin.getLogger().log(Level.WARNING, ex, () -> "Could not watch " + dir.resolve(filename)
                    + "; changes need a restart");
            return Optional.empty();
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        watcher.close();
    }

    private void watch() {
        boolean pending = false;
        long dueNanos = 0;
        int failures = 0;
        try {
            while (!closed) {
                WatchKey key = pending
                        ? watcher.poll(Math.max(dueNanos - System.nanoTime(), 0), TimeUnit.NANOSECONDS)
                        : watcher.take();
                if (key != null) {
                    if (hasChange(key)) {
                        pending = true;
                        failures = 0;
                        dueNanos = System.nanoTime() + QUIET_NANOS;
                    }
                    if (!key.reset()) {
                        logger.warning("The folder of " + file + " is gone; changes need a restart");
                        return;
                    }
                }
                if (!pending || dueNanos - System.nanoTime() > 0) continue;
                try {
                    String text = read();
                    pending = false;
                    report(text);
                } catch (IOException ex) {
                    // It may be locked or in the middle of being replaced.
                    failures++;
                    pending = failures < MAX_READ_ATTEMPTS;
                    dueNanos = System.nanoTime() + QUIET_NANOS;
                    if (!pending) {
                        logger.log(Level.WARNING, ex, () -> "Could not read " + file + "; the change is ignored");
                    }
                }
            }
        } catch (ClosedWatchServiceException ex) {
            // close() was called.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            if (!closed) {
                logger.log(Level.WARNING, ex, () -> "Stopped watching " + file + "; changes need a restart");
            }
        }
    }

    private boolean hasChange(WatchKey key) {
        boolean changed = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == OVERFLOW) {
                changed = true; // Events were lost, and ours may be one of them.
            } else if (event.context() instanceof Path name && file.resolveSibling(name).equals(file)) {
                // Paths compare like the file system does, so the case is ignored on Windows.
                changed = true;
            }
        }
        return changed;
    }

    private String read() throws IOException {
        String text = Files.readString(file);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    private void report(String text) {
        // An empty file is one that is still being written; its contents cause another event.
        if (text.isEmpty() || text.equals(lastText)) return;
        scheduler.runTask(plugin, () -> {
            if (closed) return;
            try {
                listener.accept(text);
            } catch (RuntimeException ex) {
                logger.log(Level.WARNING, ex, () -> "Error while handling the change of " + file);
            }
        });
        lastText = text;
    }
}
