package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.dbms.LeaseLostException
import dev.entree.vchest.session.SessionState
import dev.entree.vchest.support.PluginTestScope
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class ChestSaveRegressionTest {
    @Test
    fun `a serialization failure does not commit a partial chest`() {
        PluginTestScope().use { scope ->
            val player = scope.player()
            val bad = mock(ItemStack::class.java)
            `when`(bad.type).thenReturn(Material.DIAMOND)
            `when`(bad.serializeAsBytes()).thenThrow(IllegalStateException("simulated invalid item metadata"))
            val results = mutableListOf<Result<IntArray>>()
            assertTrue(ChestCommand.openChest(OpenChestContext(player, 1, onClose = { results += it })).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
            scope.inventories.single().setItem(1, bad)

            scope.closeInventory(player)
            assertTrue(scope.saves.isEmpty(), "The original chest must not be replaced by a partial item list")
            assertEquals(SessionState.FAILED, scope.plugin.sessions.find(player.uniqueId, 1)?.state)
            assertSame(bad, scope.inventories.single().contents[1], "The items must stay available")

            scope.plugin.sessions.shutdown(Duration.ofSeconds(5))
            assertAll(
                { assertTrue(results.single().isFailure, "Serialization failure must fail the whole save") },
                { assertTrue(scope.saves.isEmpty()) },
                { assertTrue(scope.releases.isEmpty(), "A release would hand out the old contents again") }
            )
        }
    }

    @Test
    fun `a failed save invokes the close callback with the original failure`() {
        PluginTestScope().use {
            val failure = SQLException("simulated connection outage")
            var notification: Result<IntArray>? = null
            val future = CompletableFuture.failedFuture<IntArray>(failure).thenAcceptSyncPrime { notification = it }
            assertThrows(CompletionException::class.java) { future.join() }
            assertNotNull(notification, "The caller must be notified when persistence fails")
            assertSame(failure, notification!!.exceptionOrNull())
        }
    }

    @Test
    fun `a save that lost its lease passes the original failure to the close callback once`() {
        PluginTestScope().use { scope ->
            val player = scope.player()
            val failure = LeaseLostException("simulated")
            scope.onSave = { CompletableFuture.failedFuture(CompletionException(failure)) }
            val results = mutableListOf<Result<IntArray>>()
            assertTrue(ChestCommand.openChest(OpenChestContext(player, 1, onClose = { results += it })).join())
            scope.closeInventory(player)
            assertSame(failure, results.single().exceptionOrNull())
        }
    }

    @Test
    fun `a successful save serializes every slot and notifies its callback once`() {
        PluginTestScope().use { scope ->
            val player = scope.player()
            val results = mutableListOf<Result<IntArray>>()
            assertTrue(ChestCommand.openChest(OpenChestContext(player, 1, onClose = { results += it })).join())
            scope.inventories.single().setItem(3, scope.item(byteArrayOf(42)))
            scope.closeInventory(player)

            assertArrayEquals(intArrayOf(1), results.single().getOrThrow())
            val saved = scope.saves.single()
            assertEquals(player.uniqueId, saved.owner)
            assertEquals(setOf(3), saved.items.keys)
            assertArrayEquals(byteArrayOf(42), saved.items[3])
        }
    }
}
