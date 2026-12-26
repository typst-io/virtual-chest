package dev.entree.vchest.dbms

import com.zaxxer.hikari.HikariDataSource
import dev.entree.vchest.JDBCContext
import dev.entree.vchest.JDBCUtils
import dev.entree.vchest.chestPlugin
import org.bukkit.plugin.Plugin
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.TransactionListener
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture

/** [leaseSeconds] is read once by the creating thread, because the database threads must not access the plugin. */
class JDBCChestRepository(
    plugin: Plugin,
    private val dataSource: HikariDataSource,
    private val sqlDialect: SQLDialect,
    private val leaseSeconds: Int = chestPlugin.timeoutSecond,
) : ChestRepository {
    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MILLIS = 50L

        private const val SQLITE_BUSY = 5
        private const val MYSQL_LOCK_WAIT_TIMEOUT = 1205
        private const val MYSQL_DEADLOCK = 1213

        @JvmStatic
        fun create(
            plugin: Plugin,
            ctx: JDBCContext,
            leaseSeconds: Int = chestPlugin.timeoutSecond,
        ): JDBCChestRepository {
            System.setProperty("org.jooq.no-tips", "true")
            System.setProperty("org.jooq.no-logo", "true")
            val sqlDialect = if (ctx.protocol == "sqlite") {
                JDBCUtils.migrateLegacySqlite(Path.of("").toAbsolutePath(), JDBCUtils.getSqliteFile(ctx))
                SQLDialect.SQLITE
            } else {
                SQLDialect.MYSQL
            }
            val dataSource = JDBCUtils.getDataSource(ctx)
            try {
                JDBCUtils.initDatabase(dataSource, ctx.classLoader, ctx.protocol)
                return JDBCChestRepository(plugin, dataSource, sqlDialect, leaseSeconds)
            } catch (ex: Throwable) {
                try {
                    dataSource.close()
                } catch (closeEx: Exception) {
                    ex.addSuppressed(closeEx)
                }
                throw ex
            }
        }
    }

    private val queries: ChestQueries = if (sqlDialect == SQLDialect.SQLITE) SQLiteQueries else MySQLQueries

    private val configuration: Configuration =
        DSL.using(dataSource, sqlDialect, Settings().withRenderSchema(false)).configuration()

    private val executor = DatabaseExecutor(
        "${plugin.name}-database",
        if (sqlDialect == SQLDialect.SQLITE) JDBCUtils.SQLITE_POOL_SIZE else JDBCUtils.MYSQL_POOL_SIZE,
    )

    /** Tells whether an attempt failed before its commit was started, and so certainly wrote nothing. */
    private class Attempt {
        var commitStarted = false
    }

    private fun isLockConflict(ex: Throwable): Boolean {
        val codes = generateSequence(ex) { it.cause }
            .filterIsInstance<SQLException>()
            .map { it.errorCode }
        return if (sqlDialect == SQLDialect.SQLITE) {
            codes.any { it == SQLITE_BUSY }
        } else {
            codes.any { it == MYSQL_DEADLOCK || it == MYSQL_LOCK_WAIT_TIMEOUT }
        }
    }

    /** Repeats [body] after a lock conflict, but never once a commit was started. */
    private fun <A> useDatabase(attempt: Attempt = Attempt(), body: (DSLContext) -> A): A {
        val ctx = DSL.using(
            configuration.derive(TransactionListener.onCommitStart { attempt.commitStarted = true })
        )
        var count = 1
        while (true) {
            try {
                return body(ctx)
            } catch (ex: Exception) {
                if (attempt.commitStarted || count >= MAX_ATTEMPTS || !isLockConflict(ex)) throw ex
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS * count)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ex
                }
                count++
            }
        }
    }

    private fun <A> useDatabaseAsync(body: (DSLContext) -> A): CompletableFuture<A> {
        return executor.submit { useDatabase(body = body) }
    }

    override fun fetchChest(
        playerUuid: UUID,
        num: Int,
        leaseId: UUID,
        playerName: String?,
    ): CompletableFuture<List<SlotDAO>?> {
        return useDatabaseAsync { queries.popChest(it, playerUuid, num, leaseId, leaseSeconds, playerName) }
    }

    override fun upsertChest(
        playerUuid: UUID,
        num: Int,
        items: Map<Int, ByteArray>,
        leaseId: UUID,
    ): CompletableFuture<IntArray> {
        return executor.submit(notRun = ::ChestNotSavedException) {
            val attempt = Attempt()
            try {
                useDatabase(attempt) { ctx ->
                    queries.upsertChest(ctx, playerUuid, num, items, leaseId) { attempt.commitStarted = true }
                }
            } catch (ex: LeaseLostException) {
                throw ex
            } catch (ex: Exception) {
                throw if (attempt.commitStarted) ex else ChestNotSavedException(ex)
            }
        }
    }

    override fun releaseChest(playerUuid: UUID, num: Int, leaseId: UUID): CompletableFuture<Boolean> {
        return useDatabaseAsync { queries.releaseChest(it, playerUuid, num, leaseId) }
    }

    override fun renewLeases(leases: Set<ChestLease>): CompletableFuture<LeaseRenewal> {
        if (leases.isEmpty()) {
            return CompletableFuture.completedFuture(LeaseRenewal(emptySet(), emptySet(), emptySet()))
        }
        val requested = leases.toSet()
        return useDatabaseAsync { queries.renewLeases(it, requested, leaseSeconds) }
    }

    override fun getOrCreatePlayer(uuid: UUID, name: String?): CompletableFuture<PlayerDAO> {
        return useDatabaseAsync { queries.getOrCreatePlayer(it, uuid, name) }
    }

    override fun getWholeSnapshot(): CompletableFuture<DatabaseSnapshotDAO> {
        return useDatabaseAsync { queries.getWholeSnapshot(it) }
    }

    override fun setWholeSnapshot(snapshot: DatabaseSnapshotDAO): CompletableFuture<Int> {
        return useDatabaseAsync { queries.setWholeSnapshot(it, snapshot) }
    }

    override fun listRecovery(playerUuid: UUID): CompletableFuture<List<ChestRecovery>> {
        return useDatabaseAsync { queries.listRecovery(it, playerUuid) }
    }

    override fun restoreRecovery(playerUuid: UUID, recoveryId: UUID): CompletableFuture<RecoveryResult> {
        return useDatabaseAsync { queries.restoreRecovery(it, playerUuid, recoveryId) }
    }

    override fun countUnmigrated(): CompletableFuture<Int> {
        return useDatabaseAsync { queries.countUnmigrated(it) }
    }

    override fun close(timeout: Duration) {
        executor.shutdown()
        try {
            executor.awaitOrReject(timeout)
        } finally {
            // Closing the pool under a running save would leave its connection, and so the SQLite file, open.
            executor.whenTerminated { dataSource.close() }
        }
    }
}
