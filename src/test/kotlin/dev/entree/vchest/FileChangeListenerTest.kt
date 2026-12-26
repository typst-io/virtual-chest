package dev.entree.vchest

import dev.entree.vchest.support.PluginTestScope
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.any
import org.mockito.Mockito.doAnswer
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/** Watches real files; only the Bukkit scheduler is replaced, and the test thread is the main thread. */
class FileChangeListenerTest {
    @TempDir lateinit var directory: Path

    private lateinit var scope: PluginTestScope
    private val file: Path get() = directory.resolve("config.yml")
    private val tasks = LinkedBlockingQueue<Runnable>()
    private val texts = mutableListOf<String>()
    private val listeners = mutableListOf<Closeable>()

    @BeforeEach
    fun setUp() {
        scope = PluginTestScope(directory.toFile())
        doAnswer { tasks += it.getArgument<Runnable>(1); null }
            .`when`(scope.scheduler).runTask(any(Plugin::class.java), any(Runnable::class.java))
    }

    @AfterEach
    fun tearDown() {
        listeners.forEach(Closeable::close)
        scope.close()
    }

    private fun watch(filename: String = "config.yml"): Closeable =
        FileChangeListener.registerPrime(filename, { texts += it }, scope.plugin).orElseThrow().also(listeners::add)

    private fun nextTask(): Runnable = checkNotNull(tasks.poll(30, TimeUnit.SECONDS)) { "The change was not reported" }

    /** Longer than the listener waits for further changes. */
    private fun assertNoTask() = assertNull(tasks.poll(2, TimeUnit.SECONDS), "Unexpected report")

    @Test
    fun `several writes are reported once with the final contents`() {
        Files.writeString(file, "a: 1")
        watch()
        for (i in 2..5) Files.writeString(file, "a: $i")
        nextTask().run()
        assertEquals(listOf("a: 5"), texts)
        assertNoTask()
    }

    @Test
    fun `a byte order mark is removed and equal contents are ignored`() {
        Files.writeString(file, "a: 1")
        watch()
        Files.writeString(file, "\uFEFFa: 1")
        assertNoTask()
        Files.writeString(file, "\uFEFFa: 2")
        nextTask().run()
        Files.writeString(file, "a: 2")
        assertNoTask()
        assertEquals(listOf("a: 2"), texts)
    }

    @Test
    fun `a replaced file is reported`() {
        Files.writeString(file, "a: 1")
        watch()
        val temporary = Files.writeString(directory.resolve("config.yml.tmp"), "a: 2")
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        nextTask().run()
        assertEquals(listOf("a: 2"), texts)
    }

    @Test
    fun `a file that is created later is reported but other files are not`() {
        watch()
        Files.writeString(directory.resolve("other.yml"), "a: 1")
        assertNoTask()
        Files.writeString(file, "a: 1")
        nextTask().run()
        assertEquals(listOf("a: 1"), texts)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `the case of the file name does not matter on Windows`() {
        Files.writeString(file, "a: 1")
        watch("Config.YML")
        Files.writeString(file, "a: 2")
        nextTask().run()
        assertEquals(listOf("a: 2"), texts)
    }

    @Test
    fun `nothing is reported after close`() {
        Files.writeString(file, "a: 1")
        val listener = watch()
        Files.writeString(file, "a: 2")
        val scheduled = nextTask()
        listener.close()
        scheduled.run()
        Files.writeString(file, "a: 3")
        assertNoTask()
        assertEquals(emptyList<String>(), texts)
    }

    @Test
    fun `invalid YAML is logged and the next valid change is still reported`() {
        Files.writeString(file, "a: 1")
        val values = mutableListOf<Int>()
        listeners += FileChangeListener.register("config.yml", { values += it.getInt("a") }, scope.plugin).orElseThrow()
        Files.writeString(file, "a: [")
        nextTask().run()
        assertEquals(emptyList<Int>(), values)
        assertEquals(listOf(Level.WARNING), scope.logs.map { it.level })
        Files.writeString(file, "a: 2")
        nextTask().run()
        assertEquals(listOf(2), values)
    }
}
