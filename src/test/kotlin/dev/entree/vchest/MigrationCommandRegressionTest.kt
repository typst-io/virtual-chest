package dev.entree.vchest

import com.zaxxer.hikari.HikariDataSource
import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.dbms.ChestDAO
import dev.entree.vchest.dbms.DatabaseSnapshotDAO
import dev.entree.vchest.dbms.PlayerDAO
import dev.entree.vchest.dbms.SlotDAO
import dev.entree.vchest.support.DatabaseFixture
import dev.entree.vchest.support.PluginTestScope
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.file.Path
import java.sql.SQLException
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

class MigrationCommandRegressionTest {
    @TempDir lateinit var directory: Path

    private fun PluginTestScope.source(snapshot: DatabaseSnapshotDAO, unmigrated: Int = 0) {
        doReturn(CompletableFuture.completedFuture(snapshot)).`when`(repository).getWholeSnapshot()
        doReturn(CompletableFuture.completedFuture(unmigrated)).`when`(repository).countUnmigrated()
    }

    private fun sender(messages: MutableList<String>): CommandSender = mock(CommandSender::class.java).also {
        doAnswer { call -> messages += call.getArgument<String>(0); null }.`when`(it).sendMessage(anyString())
    }

    @Test
    fun `failed migration writes do not report migration done`() {
        PluginTestScope().use { scope ->
            scope.source(DatabaseSnapshotDAO(emptyList(), emptyList(), emptyList()))
            val messages = mutableListOf<String>()
            // The write runs on a database thread.
            val attemptedWrite = AtomicBoolean()
            mockStatic(JDBCUtils::class.java, CALLS_REAL_METHODS).use { jdbc ->
                jdbc.`when`<Unit> { JDBCUtils.initDatabase(any(HikariDataSource::class.java), any(), anyString()) }
                    .thenAnswer { null }
                mockConstruction(HikariDataSource::class.java) { pool, _ ->
                    `when`(pool.connection).thenAnswer {
                        attemptedWrite.set(true)
                        throw SQLException("simulated migration write failure")
                    }
                }.use {
                    ChestCommand.execute(sender(messages), ChestCommand.DataMigration("mysql"))
                }
            }
            assertTrue(attemptedWrite.get(), "The destination write must actually be attempted")
            assertFalse(messages.any { it.contains("migration done", ignoreCase = true) },
                "A failed destination write must never be advertised as a completed migration")
            assertTrue(messages.any { it.contains("failed") }, "The sender must be told about the failure: $messages")
            assertFalse(scope.plugin.sessions.migrating, "Chests must be usable again after a failed migration")
        }
    }

    @Test
    fun `a migration reports success only after the items are in the target database`() {
        PluginTestScope(directory.toFile()).use { scope ->
            scope.plugin.pluginConfig = scope.plugin.pluginConfig.copy(dbProtocol = "mysql")
            val owner = UUID.randomUUID()
            scope.source(
                DatabaseSnapshotDAO(
                    listOf(PlayerDAO(5, owner, "owner")),
                    listOf(ChestDAO(1, 5)),
                    listOf(SlotDAO(0, 1, 5, byteArrayOf(42))),
                ),
                unmigrated = 3,
            )
            val messages = mutableListOf<String>()
            ChestCommand.execute(sender(messages), ChestCommand.DataMigration("sqlite"))

            assertTrue(messages.any { it.contains("migration done") }, "Unexpected messages: $messages")
            assertTrue(messages.any { it.contains("3 slot(s)") }, "Slots left behind must be reported: $messages")
            assertFalse(scope.plugin.sessions.migrating)
            DatabaseFixture.sqlite(directory.resolve("mc_virtual_chest.db")).use { db ->
                assertEquals(owner, db.slotOwner())
                assertArrayEquals(byteArrayOf(42), db.slotBytes())
            }
        }
    }
}
