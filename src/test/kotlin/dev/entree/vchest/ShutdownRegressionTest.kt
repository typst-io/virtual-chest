package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.support.PluginTestScope
import org.bukkit.inventory.Inventory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ShutdownRegressionTest {
    /** Bukkit marks the plugin as disabled before calling onDisable, so its listeners stay silent. */
    private fun PluginTestScope.disable() {
        receivesEvents = false
        plugin.onDisable()
    }

    @Test
    fun `shutdown saves a chest viewed by its owner`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
            scope.disable()

            val saved = scope.saves.single()
            assertEquals(owner.uniqueId, saved.owner)
            assertEquals(1, saved.num)
            assertArrayEquals(byteArrayOf(42), saved.items[0])
            assertFalse(scope.isViewing(owner), "Items could still be taken out of an open view")
        }
    }

    @Test
    fun `shutdown saves the viewers chest inventory under its owner UUID`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val viewer = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(viewer, 1, owner)).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
            // The owner looks at something else meanwhile.
            val ownerInventory = mock(Inventory::class.java)
            `when`(ownerInventory.contents).thenReturn(emptyArray())
            owner.openInventory(ownerInventory)
            scope.disable()

            val saved = scope.saves.single()
            assertEquals(owner.uniqueId, saved.owner, "The owner's chest must be persisted")
            assertEquals(1, saved.num)
            assertEquals(setOf(0), saved.items.keys, "The admin's diamond must not be replaced by the owner's empty inventory")
            assertArrayEquals(byteArrayOf(42), saved.items[0])
        }
    }

    @Test
    fun `shutdown closes the repository only after a running save has finished`() {
        PluginTestScope(queued = true).use { scope ->
            val events = CopyOnWriteArrayList<String>()
            val owner = scope.player()
            scope.onSave = {
                CompletableFuture.supplyAsync({
                    events += "saved"
                    intArrayOf(1)
                }, CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS))
            }
            doAnswer { events += "repository closed"; null }
                .`when`(scope.repository).close(any(Duration::class.java) ?: Duration.ZERO)
            val opening = ChestCommand.openChest(
                OpenChestContext(owner, 1, onClose = { events += if (it.isSuccess) "callback" else "failure" })
            )
            scope.drainUntil("the chest is open") { opening.isDone }
            assertTrue(opening.join())
            scope.disable()
            assertEquals(listOf("saved", "callback", "repository closed"), events.toList())
        }
    }

    @Test
    fun `shutdown after a failed start does not throw`() {
        PluginTestScope().use { scope ->
            ChestPlugin::class.java.getDeclaredField("repository").apply { isAccessible = true }.set(scope.plugin, null)
            assertDoesNotThrow { scope.disable() }
            assertEquals(emptyList<String>(), scope.logs.map { it.message })
        }
    }
}
