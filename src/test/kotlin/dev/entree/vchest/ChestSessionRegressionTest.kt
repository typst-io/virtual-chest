package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.config.PluginConfig
import dev.entree.vchest.dbms.SlotDAO
import dev.entree.vchest.heartbeat.HeartbeatEngine
import dev.entree.vchest.support.ConfigReloadScope
import dev.entree.vchest.support.PluginTestScope
import org.bukkit.Bukkit
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.scheduler.BukkitTask
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.*
import java.nio.file.Path
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

class ChestSessionRegressionTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `changing the MySQL host reconnects to the new host`() {
        val initial = PluginConfig(dbProtocol = "mysql", dbHost = "old.invalid", dbPassword = "test-password")
        ConfigReloadScope(directory, initial).use { reload ->
            reload.reload(initial.copy(dbHost = "new.invalid"))
            assertTrue(reload.configurations.last().jdbcUrl.contains("new.invalid"),
                "A changed connection setting must not be silently ignored")
        }
    }

    @Test
    fun `an unreadable stored item is not silently dropped from an opened chest`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            scope.onFetch = { CompletableFuture.completedFuture(listOf(SlotDAO(0, 1, 1, byteArrayOf(42)))) }
            mockStatic(ItemStack::class.java).use { items ->
                items.`when`<ItemStack> { ItemStack.deserializeBytes(any(ByteArray::class.java)) }
                    .thenThrow(IllegalStateException("simulated unreadable item"))
                assertFalse(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            }
            verify(owner, never().description("Closing this view would overwrite the unreadable item"))
                .openInventory(any(Inventory::class.java))
            assertEquals(scope.fetches, scope.releases, "The chest must not stay locked")
            assertTrue(scope.saves.isEmpty(), "The stored bytes must not change")
        }
    }

    @Test
    fun `every simultaneously open chest of one owner is renewed`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val admin = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(admin, 1, owner)).join())
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 2)).join())
            scope.plugin.sessions.tick(System.nanoTime() + TimeUnit.SECONDS.toNanos(16))
            assertEquals(setOf(1, 2), scope.renewals.single().map { it.num }.toSet())
            assertEquals(scope.fetches.toSet(), scope.renewals.single(), "Only the leases of these sessions count")
        }
    }

    @Test
    fun `the registered heartbeat renews an open chest`() {
        PluginTestScope().use { scope ->
            lateinit var heartbeat: Runnable
            val task = mock(BukkitTask::class.java)
            `when`(scope.scheduler.runTaskTimer(any(Plugin::class.java), any(Runnable::class.java), anyLong(), anyLong()))
                .thenAnswer { heartbeat = it.getArgument(1); task }
            scope.plugin.timeoutSecond = ChestPlugin.MIN_LEASE_SECONDS
            val owner = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            HeartbeatEngine.register(scope.plugin)
            try {
                // A quarter of the shortest lease is less than four seconds.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (scope.renewals.isEmpty() && System.nanoTime() < deadline) {
                    heartbeat.run()
                    Thread.sleep(50)
                }
            } finally {
                HeartbeatEngine.cancel()
            }
            assertEquals(listOf(scope.fetches.toSet()), scope.renewals)
        }
    }

    @Test
    fun `a viewer who disconnects during the fetch leaves no open session`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val pending = CompletableFuture<List<SlotDAO>?>()
            scope.onFetch = { pending }
            val opening = ChestCommand.openChest(OpenChestContext(owner, 1))
            `when`(owner.isOnline).thenReturn(false)
            pending.complete(emptyList())
            assertFalse(opening.join())
            assertTrue(scope.openingChests.isEmpty(), "Heartbeats would keep the chest locked until restart")
            assertTrue(scope.plugin.sessions.all.isEmpty(), "Heartbeats would keep the chest locked until restart")
            assertEquals(scope.fetches, scope.releases)
        }
    }

    @Test
    fun `an invalid hex colour in the title does not leave a leased chest unopened`() {
        PluginTestScope().use { scope ->
            scope.plugin.pluginConfig = scope.plugin.pluginConfig.copy(chestTitle = "<#GGGGGG>Chest</#FFFFFF>")
            val owner = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join(),
                "The lease was taken but the chest never opened")
            assertTrue(scope.isViewing(owner))
        }
    }

    @Test
    fun `invalid hex colours do not make colorize throw`() {
        assertAll(
            { assertDoesNotThrow { ColorUtils.colorize("<#GGGGGG>Chest</#FFFFFF>") } },
            { assertDoesNotThrow { ColorUtils.colorize("&{#GGGGGG}Chest") } }
        )
    }

    @Test
    fun `a locked chest is not also reported as cancelled`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            `when`(owner.hasPermission(anyString())).thenReturn(true)
            val messages = mutableListOf<String>()
            doAnswer { messages += it.getArgument<String>(0); null }.`when`(owner).sendMessage(anyString())
            scope.onFetch = { CompletableFuture.completedFuture(null) }
            ChestCommand.execute(owner, ChestCommand.OpenChest(Optional.of(1)))
            assertEquals(1, messages.size, "Unexpected messages: $messages")
        }
    }

    @Test
    fun `a throwing callback is invoked only once`() {
        PluginTestScope().use {
            var calls = 0
            runCatching {
                CompletableFuture.completedFuture(1).thenAcceptSyncPrime {
                    calls++
                    error("simulated callback failure")
                }.join()
            }
            assertEquals(1, calls)
        }
    }

    @Test
    fun `an Error in an asynchronous task completes its future`() {
        PluginTestScope().use { scope ->
            doReturn(true).`when`(scope.plugin).isEnabled
            scope.bukkit.`when`<Boolean> { Bukkit.isPrimaryThread() }.thenReturn(true)
            lateinit var work: Runnable
            val task = mock(BukkitTask::class.java)
            `when`(scope.scheduler.runTaskLaterAsynchronously(any(Plugin::class.java), any(Runnable::class.java), anyLong()))
                .thenAnswer { work = it.getArgument(1); task }
            val future = scope.plugin.futureTaskAsync(supplier = Supplier<Int> { throw NoClassDefFoundError("simulated") })
            runCatching { work.run() }
            assertTrue(future.isCompletedExceptionally, "Callers would wait forever")
        }
    }
}
