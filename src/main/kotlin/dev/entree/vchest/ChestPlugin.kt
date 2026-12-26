package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.config.PluginConfig
import dev.entree.vchest.config.PluginConfig.Companion.dbName
import dev.entree.vchest.dbms.ChestRepository
import dev.entree.vchest.dbms.JDBCChestRepository
import dev.entree.vchest.dbms.SQLEngine
import dev.entree.vchest.heartbeat.HeartbeatEngine
import dev.entree.vchest.inventory.InventoryEngine
import dev.entree.vchest.session.ChestSessions
import io.typst.bukkit.kotlin.serialization.bukkitPluginYaml
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.bstats.bukkit.Metrics
import org.bukkit.Bukkit
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitRunnable
import org.bukkit.scheduler.BukkitTask
import java.io.Closeable
import java.io.File
import java.text.NumberFormat
import java.time.Duration
import java.util.*
import java.util.concurrent.*
import java.util.logging.Level


fun nfmt(number: Number): String =
    NumberFormat.getNumberInstance().format(number)

val chestPlugin: ChestPlugin get() = JavaPlugin.getPlugin(ChestPlugin::class.java)

fun <A, B> CompletableFuture<A>.thenApplySync(f: (A) -> B): CompletableFuture<B> {
    return thenApplyAsync(f, chestPlugin.syncExecutor)
}

/** Calls [f] once on the main thread, with the value or with the original failure. */
fun <A> CompletableFuture<A>.thenAcceptSyncPrime(f: (Result<A>) -> Unit): CompletableFuture<A> {
    val f2: (A, Throwable?) -> Unit = { a, th ->
        val result: Result<A> = if (th != null) Result.failure(th.unwrapCompletion()) else Result.success(a)
        try {
            f(result)
        } catch (ex: Throwable) {
            chestPlugin.logger.log(Level.WARNING, "Error while accepting sync", ex)
        }
    }
    return whenCompleteAsync(f2, chestPlugin.syncExecutor)
}

fun <A> CompletableFuture<A>.thenAcceptSync(f: (A) -> Unit): CompletableFuture<A> {
    return thenAcceptSyncPrime { result ->
        val failure = result.exceptionOrNull()
        if (failure != null) {
            chestPlugin.logger.log(Level.WARNING, "Error while accepting", failure)
        } else {
            f(result.getOrThrow())
        }
    }
}

class ChestPlugin : JavaPlugin() {
    val configFile: File get() = File(dataFolder, "config.yml")
    var pluginConfig: PluginConfig = PluginConfig()
    var fileListener: Closeable? = null
    val mainThreadQueue: MainThreadQueue = MainThreadQueue { logger }
    val syncExecutor: Executor = mainThreadQueue

    /** One thread for slow work that is not a query, such as creating and closing repositories. */
    val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "virtual-chest-io").apply { isDaemon = true }
    }
    val sessions: ChestSessions = ChestSessions(this)

    /** The chest last opened per owner. Only kept up to date for other plugins; [sessions] is the real state. */
    val openingChests: MutableMap<UUID, ChestViewContext> = mutableMapOf()
    var timeoutSecond: Int = 60
    lateinit var repository: ChestRepository
    private var queueTask: BukkitTask? = null

    /** Number of the latest accepted change of config.yml. Creating a repository for an older one is in vain. */
    private var reloadRequest: Int = 0

    companion object {
        val perm: String = "virtualchest.op"
        const val MIN_LEASE_SECONDS: Int = 15
        private const val MIGRATING_REASON: String =
            "because a data migration is running. Restart the server after the migration to use the new settings"
        private val SAVE_TIMEOUT: Duration = Duration.ofSeconds(15)
        private val CLOSE_TIMEOUT: Duration = Duration.ofSeconds(5)
    }

    override fun onEnable() {
        // config
        timeoutSecond = (try {
            Bukkit.spigot().spigotConfig.getInt("settings.timeout-time", -1).takeIf { it > 0 }
        } catch (_: Exception) {
            null
        } ?: 60).coerceAtLeast(MIN_LEASE_SECONDS)
        if (configFile.isFile) {
            pluginConfig = parseConfig(configFile.readText())
        } else {
            configFile.parentFile.mkdirs()
            configFile.writeText(bukkitPluginYaml.encodeToString<PluginConfig>(pluginConfig))
        }
        dataFolder.resolve("example-config.yml").writeText(bukkitPluginYaml.encodeToString(PluginConfig.example))
        // Changes are reported on the main thread, so none arrives before the repository below is set.
        fileListener = FileChangeListener.registerPrime("config.yml", ::reloadConfig, this).orElse(null)

        val jdbcCtx = getJDBCContext()
        repository = JDBCChestRepository.create(this, jdbcCtx, timeoutSecond)

        queueTask = object : BukkitRunnable() {
            override fun run() = mainThreadQueue.drain()
        }.runTaskTimer(this, 1L, 1L)

        // events
        ChestCommand.register(this)
        SQLEngine.register(this)
        InventoryEngine.register(this)
        startMetrics()
        HeartbeatEngine.register(this)
    }

    /** Throws if [text] cannot be used, before anything connects to a database. */
    private fun parseConfig(text: String): PluginConfig {
        val config = bukkitPluginYaml.decodeFromString<PluginConfig>(text.removePrefix("\uFEFF"))
        val problems = config.validate()
        require(problems.isEmpty()) { "config.yml is invalid: ${problems.joinToString("; ")}" }
        if (config.chestSizeRow !in 1..6) {
            logger.warning(
                "chestSizeRow must be between 1 and 6, but it is ${config.chestSizeRow}; " +
                        "using ${config.chestSizeRow.coerceIn(1, 6)}"
            )
        }
        return config
    }

    // region reload
    private fun reloadConfig(text: String) {
        if (sessions.isShutdown) return
        val newConfig = try {
            parseConfig(text)
        } catch (ex: Exception) {
            logger.log(Level.SEVERE, "Could not reload config.yml; the previous settings stay in use", ex)
            return
        }
        val request = ++reloadRequest
        if (newConfig.usesSameDatabase(pluginConfig)) {
            pluginConfig = newConfig
            logger.info("config.yml reloaded.")
        } else if (sessions.migrating) {
            logger.warning("config.yml was not reloaded, $MIGRATING_REASON")
        } else {
            createRepository(request, newConfig)
        }
    }

    /** Connects in the background; until that has succeeded, the current repository stays in use. */
    private fun createRepository(request: Int, newConfig: PluginConfig) {
        val context = getJDBCContext(newConfig)
        val leaseSeconds = timeoutSecond
        logger.info("The database settings changed. Connecting to the ${newConfig.dbProtocol} database...")
        ioExecutor.execute {
            val created = runCatching { JDBCChestRepository.create(this, context, leaseSeconds) }
            try {
                syncExecutor.execute { switchRepository(request, newConfig, created) }
            } catch (_: RejectedExecutionException) {
                // The plugin was disabled meanwhile.
                created.onSuccess(::closeUnused)
            }
        }
    }

    private fun switchRepository(request: Int, newConfig: PluginConfig, created: Result<ChestRepository>) {
        val newRepository = created.getOrElse { ex ->
            logger.log(
                Level.SEVERE,
                "Could not connect to the ${newConfig.dbProtocol} database of the changed config.yml; the previous " +
                        "settings stay in use. Change config.yml again or restart the server to retry",
                ex
            )
            return
        }
        val refusal = when {
            sessions.isShutdown -> "because the server is stopping"
            request != reloadRequest -> "because the file was changed again"
            sessions.migrating -> MIGRATING_REASON
            else -> null
        }
        if (refusal != null) {
            logger.warning("The database settings of config.yml were not applied, $refusal")
            closeUnused(newRepository)
            return
        }
        val oldRepository = repository
        val oldProtocol = pluginConfig.dbProtocol
        repository = newRepository
        pluginConfig = newConfig
        // Open chests are still saved to the repository they came from.
        sessions.retire(oldRepository)
        logger.info("config.yml reloaded. The database changed from $oldProtocol to ${newConfig.dbProtocol}.")
        logger.warning("Changing the database does not move the stored chests; use /vc migration for that.")
    }

    private fun closeUnused(unused: ChestRepository) {
        val close = Runnable {
            try {
                unused.close()
            } catch (ex: Throwable) {
                logger.log(Level.WARNING, "Could not close an unused chest repository", ex)
            }
        }
        try {
            ioExecutor.execute(close)
        } catch (_: RejectedExecutionException) {
            close.run()
        }
    }
    // endregion

    private fun startMetrics() {
        // Other plugins share this property, so it is only changed while the constructor reads it.
        val key = "bstats.relocatecheck"
        val previous = System.getProperty(key)
        System.setProperty(key, "false")
        try {
            Metrics(this, 27796)
        } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }

    override fun onDisable() {
        shutdownStep("stop watching config.yml") {
            fileListener?.close()
            fileListener = null
        }
        shutdownStep("stop the heartbeat") { HeartbeatEngine.cancel() }
        shutdownStep("stop the main thread queue task") {
            queueTask?.cancel()
            queueTask = null
        }
        shutdownStep("save the open chests") { sessions.shutdown(SAVE_TIMEOUT) }

        val deadline = System.nanoTime() + CLOSE_TIMEOUT.toNanos()
        shutdownStep("close the chest repositories") { closeRepositories(deadline) }
        shutdownStep("stop the IO thread") { closeIoExecutor(deadline) }
        shutdownStep("finish the main thread queue") { mainThreadQueue.close() }
        shutdownStep("check the data migration") {
            if (sessions.migrating) {
                logger.warning("The server stopped during a data migration. Check the target database and run it again.")
            }
        }
    }

    /** Runs one step of [onDisable]; its failure must not keep the following steps from running. */
    private fun shutdownStep(name: String, f: () -> Unit) {
        try {
            f()
        } catch (ex: Throwable) {
            logger.log(Level.SEVERE, "Error during shutdown: could not $name", ex)
        }
    }

    private fun closeRepositories(deadline: Long) {
        val current = if (::repository.isInitialized) listOf(repository) else emptyList()
        for (repo in (current + sessions.takeRetired()).distinct()) {
            shutdownStep("close a chest repository") {
                repo.close(Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(0)))
            }
        }
    }

    private fun closeIoExecutor(deadline: Long) {
        ioExecutor.shutdown()
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
        if (!ioExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
            ioExecutor.shutdownNow()
            logger.warning("Database maintenance work was still running at shutdown and was interrupted")
        }
    }

    fun getJDBCContext(config: PluginConfig = pluginConfig): JDBCContext {
        val ctx = when (config.dbProtocol) {
            "mysql" -> {
                JDBCContext.ofMySQL(
                    logger,
                    config.dbHost,
                    config.dbPort.toString(),
                    config.dbUsername,
                    config.dbPassword,
                    dbName
                )
            }

            "sqlite" -> {
                JDBCContext.ofSqlite(logger, dbName, dataFolder)
            }

            else -> {
                throw RuntimeException("Unknown sql protocol: ${config.dbProtocol}")
            }
        }
        return ctx.copy(classLoader = classLoader)
    }
}
