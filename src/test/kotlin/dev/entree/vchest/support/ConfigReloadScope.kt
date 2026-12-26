package dev.entree.vchest.support

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.entree.vchest.FileChangeListener
import dev.entree.vchest.JDBCUtils
import dev.entree.vchest.config.PluginConfig
import dev.entree.vchest.heartbeat.HeartbeatEngine
import io.typst.bukkit.kotlin.serialization.bukkitPluginYaml
import io.typst.command.bukkit.BukkitCommands
import kotlinx.serialization.encodeToString
import org.bstats.bukkit.Metrics
import org.bukkit.plugin.Plugin
import org.bukkit.scheduler.BukkitTask
import org.mockito.Mockito.*
import java.io.Closeable
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/**
 * Invokes the real onEnable and its real file-reload callback, intercepting external resources.
 *
 * With [deferredIo], repositories of a reload are only created when the test runs [io].
 */
class ConfigReloadScope(
    directory: Path,
    initial: PluginConfig = PluginConfig(dbPassword = "test-password"),
    deferredIo: Boolean = false,
) : Closeable {
    val io = TestExecutor(deferredIo)
    val scope = PluginTestScope(directory.toFile(), ioExecutor = io)
    val configurations = mutableListOf<HikariConfig>()
    val pools = mutableListOf<HikariDataSource>()

    /** Pools are closed by the database threads. */
    val closedPools: MutableSet<HikariDataSource> = ConcurrentHashMap.newKeySet()

    /** Stands for connecting and migrating; throws if the database cannot be used. */
    var onInitDatabase: () -> Unit = {}

    /** What a pool hands out. Called on the database threads. */
    @Volatile
    var onConnect: (HikariDataSource) -> Connection = {
        throw SQLException("database boundary mocked in lifecycle tests")
    }
    private val resources = mutableListOf<AutoCloseable>(scope)
    private lateinit var reloadListener: Consumer<String>

    init {
        try {
            resources += mockStatic(JDBCUtils::class.java, CALLS_REAL_METHODS).apply {
                `when`<Unit> { JDBCUtils.initDatabase(any(HikariDataSource::class.java), any(), anyString()) }
                    .thenAnswer { onInitDatabase(); null }
            }
            resources += mockConstruction(HikariDataSource::class.java) { pool, context ->
                pools += pool
                configurations += context.arguments().single() as HikariConfig
                doAnswer { closedPools += pool; null }.`when`(pool).close()
                doAnswer { onConnect(pool) }.`when`(pool).connection
            }
            resources += mockStatic(FileChangeListener::class.java).apply {
                `when`<Optional<Closeable>> {
                    FileChangeListener.registerPrime(eq("config.yml"), any(), eq(scope.plugin))
                }.thenAnswer {
                    reloadListener = it.getArgument(1)
                    Optional.empty<Closeable>()
                }
            }
            resources += mockStatic(BukkitCommands::class.java)
            resources += mockConstruction(Metrics::class.java)
            val task = mock(BukkitTask::class.java)
            `when`(scope.scheduler.runTaskTimer(any(Plugin::class.java), any(Runnable::class.java), anyLong(), anyLong()))
                .thenReturn(task)
            scope.plugin.configFile.writeText(bukkitPluginYaml.encodeToString(initial))
            scope.plugin.onEnable()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun reload(config: PluginConfig) = reload(bukkitPluginYaml.encodeToString(config))

    /** What the file watcher does after config.yml was changed to [text]. */
    fun reload(text: String) = reloadListener.accept(text)

    override fun close() {
        HeartbeatEngine.cancel()
        resources.asReversed().forEach { it.close() }
    }
}
