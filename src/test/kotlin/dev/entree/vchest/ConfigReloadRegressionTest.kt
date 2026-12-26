package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.config.PluginConfig
import dev.entree.vchest.dbms.SlotDAO
import dev.entree.vchest.support.ConfigReloadScope
import io.typst.bukkit.kotlin.serialization.bukkitPluginYaml
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

class ConfigReloadRegressionTest {
    @TempDir lateinit var directory: Path

    private val mysql = PluginConfig(dbProtocol = "mysql", dbPassword = "test-password")

    @Test
    fun `switching from SQLite to MySQL connects using the new configuration`() {
        ConfigReloadScope(directory).use { reload ->
            reload.reload(PluginConfig(dbProtocol = "mysql", dbPassword = "test-password"))
            assertEquals("mysql", reload.scope.plugin.pluginConfig.dbProtocol)
            assertEquals(2, reload.configurations.size)
            assertTrue(reload.configurations.last().jdbcUrl.startsWith("jdbc:mysql:"),
                "The replacement repository must use newConfig rather than the old SQLite settings")
        }
    }

    @Test
    fun `a datasource switch preserves changes from a chest that is already open`() {
        ConfigReloadScope(directory).use { reload ->
            val scope = reload.scope
            val owner = scope.player()
            val ownerId = owner.uniqueId
            val oldRepository = spy(scope.plugin.repository)
            scope.plugin.repository = oldRepository
            val oldPool = reload.pools.single()
            var saved: Map<Int, ByteArray>? = null
            doReturn(CompletableFuture.completedFuture(emptyList<SlotDAO>()))
                .`when`(oldRepository)
                .fetchChest(eq(ownerId) ?: ownerId, eq(1), any(UUID::class.java) ?: ownerId, any())
            doAnswer {
                if (oldPool in reload.closedPools) CompletableFuture.failedFuture<IntArray>(SQLException("old datasource closed"))
                else {
                    saved = it.getArgument(2)
                    CompletableFuture.completedFuture(intArrayOf(1))
                }
            }.`when`(oldRepository).upsertChest(eq(ownerId) ?: ownerId, eq(1), anyMap(), any(UUID::class.java) ?: ownerId)

            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
            reload.reload(mysql)
            assertNotSame(oldRepository, scope.plugin.repository)
            assertTrue(reload.closedPools.isEmpty(), "The open chest still needs its old datasource")

            scope.closeInventory(owner)
            assertNotNull(saved, "An open chest must stay saveable until its old repository is drained")
            assertArrayEquals(byteArrayOf(42), saved!![0])
            assertEquals(setOf(oldPool), reload.closedPools, "The old datasource must be closed after the last save")
        }
    }

    @Test
    fun `changing only the chest title leaves the datasource usable`() {
        ConfigReloadScope(directory).use { reload ->
            val before = reload.scope.plugin.repository
            reload.reload(reload.scope.plugin.pluginConfig.copy(chestTitle = "Updated title"))
            assertSame(before, reload.scope.plugin.repository)
            assertTrue(reload.closedPools.isEmpty())
            assertEquals("Updated title", reload.scope.plugin.pluginConfig.chestTitle)
        }
    }

    @Test
    fun `MySQL settings are irrelevant while SQLite is used`() {
        ConfigReloadScope(directory).use { reload ->
            val before = reload.scope.plugin.repository
            val changed = reload.scope.plugin.pluginConfig.copy(dbHost = "new.invalid", dbPort = 0, dbPassword = "new")
            reload.reload(changed)
            assertSame(before, reload.scope.plugin.repository)
            assertEquals(1, reload.configurations.size)
            assertEquals(changed, reload.scope.plugin.pluginConfig)
        }
    }

    @Test
    fun `a failed connection keeps the previous database in use`() {
        ConfigReloadScope(directory).use { reload ->
            val scope = reload.scope
            scope.plugin.repository = scope.repository
            val configBefore = scope.plugin.pluginConfig
            val owner = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))

            reload.onInitDatabase = { throw IllegalStateException("simulated connection failure") }
            reload.reload(mysql)
            assertSame(scope.repository, scope.plugin.repository)
            assertEquals(configBefore, scope.plugin.pluginConfig)
            assertEquals(2, reload.pools.size)
            assertEquals(setOf(reload.pools[1]), reload.closedPools, "Only the unusable pool may be closed")
            assertEquals(1, scope.logs.count { it.level == Level.SEVERE })

            scope.closeInventory(owner)
            assertArrayEquals(byteArrayOf(42), scope.saves.single().items[0])

            reload.onInitDatabase = {}
            reload.reload(mysql)
            assertEquals(mysql, scope.plugin.pluginConfig, "The same settings must be retried")
            assertNotSame(scope.repository, scope.plugin.repository)
        }
    }

    @Test
    fun `an invalid configuration is rejected before connecting`() {
        ConfigReloadScope(directory).use { reload ->
            val plugin = reload.scope.plugin
            val repositoryBefore = plugin.repository
            val configBefore = plugin.pluginConfig
            val invalid = listOf(
                "dbProtocol: [",
                bukkitPluginYaml.encodeToString(mysql.copy(dbProtocol = "postgres")),
                bukkitPluginYaml.encodeToString(mysql.copy(dbPort = 0)),
                bukkitPluginYaml.encodeToString(mysql.copy(dbPort = 65536)),
            )
            for ((index, text) in invalid.withIndex()) {
                reload.reload(text)
                assertEquals(index + 1, reload.scope.logs.count { it.level == Level.SEVERE }, "Not reported: $text")
            }
            assertEquals(1, reload.configurations.size)
            assertSame(repositoryBefore, plugin.repository)
            assertEquals(configBefore, plugin.pluginConfig)
            assertTrue(reload.closedPools.isEmpty())
        }
    }

    @Test
    fun `an invalid configuration stops the start before a database is created`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            ConfigReloadScope(directory, PluginConfig(dbProtocol = "postgres", dbPassword = "test-password")).close()
        }
        assertTrue(failure.message!!.contains("dbProtocol"), "Unexpected message: ${failure.message}")
    }

    @Test
    fun `only the latest of several database changes is applied`() {
        ConfigReloadScope(directory, deferredIo = true).use { reload ->
            reload.reload(mysql.copy(dbHost = "first.invalid"))
            reload.reload(mysql.copy(dbHost = "second.invalid"))
            val before = reload.scope.plugin.repository
            reload.io.runNext()
            assertSame(before, reload.scope.plugin.repository, "The first request is outdated")
            reload.io.runAll()

            assertEquals("second.invalid", reload.scope.plugin.pluginConfig.dbHost)
            assertTrue(reload.configurations.last().jdbcUrl.contains("second.invalid"))
            assertEquals(3, reload.pools.size)
            assertEquals(reload.pools.take(2).toSet(), reload.closedPools)
        }
    }

    @Test
    fun `a repository that is ready only after the shutdown started is closed`() {
        ConfigReloadScope(directory, deferredIo = true).use { reload ->
            reload.reload(mysql)
            reload.scope.receivesEvents = false
            reload.scope.plugin.onDisable()
            assertEquals(2, reload.pools.size)
            assertEquals(reload.pools.toSet(), reload.closedPools)
            assertEquals("sqlite", reload.scope.plugin.pluginConfig.dbProtocol)
        }
    }

    @Test
    fun `the database cannot be changed during a data migration`() {
        ConfigReloadScope(directory, deferredIo = true).use { reload ->
            val plugin = reload.scope.plugin
            val before = plugin.repository
            plugin.sessions.migrating = true
            reload.reload(mysql)
            assertEquals(0, reload.io.pending)
            assertEquals(1, reload.configurations.size)

            // The migration starts while the new repository is being created.
            plugin.sessions.migrating = false
            reload.reload(mysql)
            plugin.sessions.migrating = true
            reload.io.runAll()
            assertSame(before, plugin.repository)
            assertEquals("sqlite", plugin.pluginConfig.dbProtocol)
            assertEquals(setOf(reload.pools[1]), reload.closedPools)
        }
    }

    @Test
    fun `the example configuration does not contain real settings`() {
        val initial = PluginConfig(dbHost = "private.invalid", dbUsername = "private-user", dbPassword = "private-password")
        ConfigReloadScope(directory, initial).use {
            val text = Files.readString(directory.resolve("example-config.yml"))
            assertFalse(text.contains("private"), text)
            val example = bukkitPluginYaml.decodeFromString<PluginConfig>(text)
            assertEquals("password", example.dbPassword, "The password must not come from the environment")
            assertEquals("localhost", example.dbHost)
            assertEquals("root", example.dbUsername)
        }
    }
}
