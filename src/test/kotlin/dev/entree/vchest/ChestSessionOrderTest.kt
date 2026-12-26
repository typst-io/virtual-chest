package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.dbms.ChestNotSavedException
import dev.entree.vchest.dbms.LeaseLostException
import dev.entree.vchest.dbms.LeaseRenewal
import dev.entree.vchest.dbms.SlotDAO
import dev.entree.vchest.inventory.InventoryEngine
import dev.entree.vchest.session.ChestSessions
import dev.entree.vchest.session.SessionState
import dev.entree.vchest.support.PluginTestScope
import io.typst.command.CommandCancellationException
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.mockito.stubbing.Answer
import java.sql.SQLException
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The order of fetches, saves, retries and renewals, and who gets the items if a lease is lost. */
class ChestSessionOrderTest {
    private fun seconds(value: Long): Long = TimeUnit.SECONDS.toNanos(value)

    /** Everything that is put into the own inventory of [player] from now on. */
    private fun givenTo(player: Player): List<ItemStack> {
        val given = mutableListOf<ItemStack>()
        val inventory = mock(PlayerInventory::class.java, Answer<Any?> { call ->
            if (call.method.name == "addItem") {
                given += call.arguments.filterIsInstance<ItemStack>()
                HashMap<Int, ItemStack>()
            } else {
                RETURNS_DEFAULTS.answer(call)
            }
        })
        `when`(player.inventory).thenReturn(inventory)
        return given
    }

    private fun messagesTo(player: Player): List<String> {
        val messages = mutableListOf<String>()
        doAnswer { messages += it.getArgument<String>(0); null }.`when`(player).sendMessage(anyString())
        return messages
    }

    private fun amounts(items: List<ItemStack>): Map<Byte, Int> =
        items.associate { it.serializeAsBytes().single() to it.amount }

    // region reopening
    @Test
    fun `a chest is fetched again only after its save has finished`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val saving = CompletableFuture<IntArray>()
            scope.onSave = { saving }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())

            val reopening = ChestCommand.openChest(OpenChestContext(owner, 1))
            assertEquals(1, scope.saves.size)
            assertEquals(1, scope.fetches.size, "The fetch would read the contents from before the save")
            assertFalse(reopening.isDone)
            assertFalse(scope.isViewing(owner), "The old view must be closed")

            saving.complete(intArrayOf(1))
            assertTrue(reopening.join())
            assertEquals(2, scope.fetches.size)
            assertNotEquals(scope.fetches[0].leaseId, scope.fetches[1].leaseId, "A lease id must not be reused")
        }
    }

    @Test
    fun `a chest is not fetched again if its save fails`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val messages = messagesTo(owner)
            val saving = CompletableFuture<IntArray>()
            scope.onSave = { saving }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            val reopening = ChestCommand.openChest(OpenChestContext(owner, 1))

            saving.completeExceptionally(ChestNotSavedException(SQLException("simulated")))
            assertFalse(reopening.join())
            assertEquals(1, scope.fetches.size)
            assertEquals(listOf(ChestSessions.OPEN_FAILED_MESSAGE), messages)
            assertEquals(SessionState.FAILED, scope.plugin.sessions.find(owner.uniqueId, 1)?.state)
            assertTrue(scope.releases.isEmpty(), "A release would discard the unsaved changes")
        }
    }

    @Test
    fun `an owner cannot take a chest from an operator but an operator can take it over`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val admin = scope.player()
            val otherAdmin = scope.player()
            `when`(otherAdmin.hasPermission(ChestPlugin.perm)).thenReturn(true)
            assertTrue(ChestCommand.openChest(OpenChestContext(admin, 1, owner)).join())

            assertFalse(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            assertTrue(scope.isViewing(admin))
            assertTrue(scope.saves.isEmpty())
            assertEquals(1, scope.fetches.size)

            assertTrue(ChestCommand.openChest(OpenChestContext(otherAdmin, 1, owner)).join())
            assertFalse(scope.isViewing(admin))
            assertTrue(scope.isViewing(otherAdmin))
            assertEquals(1, scope.saves.size)
            assertEquals(2, scope.fetches.size)
        }
    }

    @Test
    fun `a chest that could not be serialized can be opened again without a fetch`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val results = mutableListOf<String>()
            val bad = mock(ItemStack::class.java)
            `when`(bad.type).thenReturn(Material.DIAMOND)
            `when`(bad.serializeAsBytes()).thenThrow(IllegalStateException("simulated invalid item metadata"))
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1, onClose = { results += "first ${it.isSuccess}" })).join())
            val inventory = scope.inventories.single()
            inventory.setItem(0, scope.item(byteArrayOf(1)))
            inventory.setItem(1, bad)
            scope.closeInventory(owner)
            assertTrue(scope.saves.isEmpty())

            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1, onClose = { results += "second ${it.isSuccess}" })).join())
            assertEquals(1, scope.fetches.size, "The stored contents are older than the ones in memory")
            assertSame(inventory, scope.inventories.single())
            assertTrue(results.isEmpty(), "Nothing was saved yet: $results")

            inventory.setItem(1, null)
            scope.closeInventory(owner)
            assertEquals(setOf(0), scope.saves.single().items.keys)
            assertEquals(listOf("first true", "second true"), results)
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }

    @Test
    fun `a viewer who quits leaves a saved chest`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            scope.inventories.single().setItem(2, scope.item(byteArrayOf(42)))
            val quit = mock(PlayerQuitEvent::class.java)
            `when`(quit.player).thenReturn(owner)
            InventoryEngine.onQuit(quit)
            assertArrayEquals(byteArrayOf(42), scope.saves.single().items[2])
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }

    @Test
    fun `chest numbers below one are rejected without database access`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            `when`(owner.hasPermission(anyString())).thenReturn(true)
            val messages = messagesTo(owner)
            for (num in listOf(0, -1)) {
                assertFalse(ChestCommand.openChest(OpenChestContext(owner, num)).join())
                assertThrows(CommandCancellationException::class.java) {
                    ChestCommand.execute(owner, ChestCommand.OpenChest(Optional.of(num)))
                }
                assertThrows(CommandCancellationException::class.java) {
                    ChestCommand.execute(owner, ChestCommand.OpenChestOthers(owner, num))
                }
            }
            assertEquals(List(2) { ChestSessions.INVALID_NUM_MESSAGE }, messages)
            assertTrue(scope.fetches.isEmpty())
            verify(scope.manager, never()).callEvent(any(Event::class.java))
        }
    }
    // endregion

    // region retries
    @Test
    fun `a save with an unknown outcome is repeated with the same bytes and lease`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val results = mutableListOf<Result<IntArray>>()
            scope.onSave = {
                if (scope.saves.size == 1) CompletableFuture.failedFuture(SQLException("simulated outage during the commit"))
                else CompletableFuture.completedFuture(intArrayOf(1))
            }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1, onClose = { results += it })).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
            scope.closeInventory(owner)

            val session = scope.plugin.sessions.find(owner.uniqueId, 1)!!
            assertEquals(SessionState.FAILED, session.state)
            assertTrue(session.unknownOutcome)
            assertTrue(results.isEmpty(), "The save is not finished yet")
            scope.plugin.sessions.tick(session.nextRetryNanos - 1)
            assertEquals(1, scope.saves.size, "The retry came too early")

            scope.plugin.sessions.tick(System.nanoTime() + ChestSessions.RETRY_NANOS)
            val (first, second) = scope.saves
            assertEquals(2, scope.saves.size)
            assertEquals(first.leaseId, second.leaseId)
            assertEquals(setOf(0), second.items.keys)
            assertArrayEquals(byteArrayOf(42), first.items[0])
            assertArrayEquals(byteArrayOf(42), second.items[0])
            assertTrue(results.single().isSuccess)
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }

    /** Closes a chest with one added item; the first save fails with [firstFailure], the retry has lost the lease. */
    private fun loseOnRetry(firstFailure: Throwable, check: (given: List<ItemStack>, results: List<Result<IntArray>>) -> Unit) {
        PluginTestScope().use { scope ->
            scope.readStoredItems()
            val owner = scope.player()
            val given = givenTo(owner)
            val results = mutableListOf<Result<IntArray>>()
            scope.onSave = {
                CompletableFuture.failedFuture(if (scope.saves.size == 1) firstFailure else LeaseLostException("simulated"))
            }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1, onClose = { results += it })).join())
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
            scope.closeInventory(owner)
            assertTrue(given.isEmpty(), "The retry may still succeed")
            scope.plugin.sessions.tick(System.nanoTime() + ChestSessions.RETRY_NANOS)
            assertEquals(2, scope.saves.size)
            assertTrue(scope.plugin.sessions.all.isEmpty())
            check(given, results)
        }
    }

    @Test
    fun `items that may already be stored are not given back`() {
        loseOnRetry(SQLException("simulated outage during the commit")) { given, results ->
            assertTrue(given.isEmpty(), "The items would exist twice")
            assertTrue(results.single().exceptionOrNull() is LeaseLostException)
        }
    }

    @Test
    fun `items that were certainly not stored are given back`() {
        loseOnRetry(ChestNotSavedException(SQLException("simulated"))) { given, results ->
            assertEquals(mapOf(42.toByte() to 1), amounts(given))
            assertTrue(results.single().exceptionOrNull() is LeaseLostException)
        }
    }

    @Test
    fun `a failed release is repeated`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            scope.onFetch = { CompletableFuture.failedFuture(SQLException("simulated")) }
            scope.onRelease = {
                if (scope.releases.size == 1) CompletableFuture.failedFuture(SQLException("simulated"))
                else CompletableFuture.completedFuture(true)
            }
            assertFalse(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            assertEquals(1, scope.releases.size)
            assertEquals(1, scope.plugin.sessions.all.size, "The chest would stay locked")

            scope.plugin.sessions.tick(System.nanoTime() + ChestSessions.RETRY_NANOS)
            assertEquals(List(2) { scope.fetches.single() }, scope.releases)
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }
    // endregion

    // region leases
    @Test
    fun `a lease lost while the chest is open returns only the added items`() {
        PluginTestScope().use { scope ->
            scope.readStoredItems()
            val owner = scope.player()
            val given = givenTo(owner)
            val messages = messagesTo(owner)
            val results = mutableListOf<Result<IntArray>>()
            scope.onFetch = { CompletableFuture.completedFuture(listOf(SlotDAO(0, 1, 1, byteArrayOf(1)))) }
            scope.onRenew = { CompletableFuture.completedFuture(LeaseRenewal(emptySet(), it, emptySet())) }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1, onClose = { results += it })).join())
            val inventory = scope.inventories.single()
            // One of the three was stored before.
            inventory.setItem(0, scope.item(byteArrayOf(1), amount = 3))
            inventory.setItem(1, scope.item(byteArrayOf(2)))

            scope.plugin.sessions.tick(System.nanoTime() + seconds(16))
            assertEquals(1, scope.renewals.size)
            assertEquals(mapOf(1.toByte() to 2, 2.toByte() to 1), amounts(given))
            assertFalse(scope.isViewing(owner))
            assertTrue(inventory.contents.all { it == null }, "The items could be taken a second time")
            assertTrue(scope.saves.isEmpty())
            assertTrue(scope.releases.isEmpty())
            assertEquals(1, messages.size, "Unexpected messages: $messages")
            assertTrue(results.single().exceptionOrNull() is LeaseLostException)
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }

    @Test
    fun `nobody receives items during the shutdown`() {
        PluginTestScope().use { scope ->
            scope.readStoredItems()
            val owner = scope.player()
            val given = givenTo(owner)
            scope.onSave = { CompletableFuture.failedFuture(LeaseLostException("simulated")) }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            val bytes = byteArrayOf(42, 43, 44)
            scope.inventories.single().setItem(0, scope.item(bytes))

            scope.receivesEvents = false
            scope.plugin.sessions.shutdown(Duration.ofSeconds(5))
            assertTrue(given.isEmpty(), "The player data may already have been saved")
            val encoded = Base64.getEncoder().encodeToString(bytes)
            assertEquals(1, scope.logs.count { encoded in it.message }, "The item must be recoverable from the log")
        }
    }

    @Test
    fun `renewals neither overlap nor run without a chest`() {
        PluginTestScope().use { scope ->
            val now = System.nanoTime()
            scope.plugin.sessions.tick(now + seconds(100))
            assertTrue(scope.renewals.isEmpty(), "There is nothing to renew")

            val renewing = CompletableFuture<LeaseRenewal>()
            scope.onRenew = { renewing }
            assertTrue(ChestCommand.openChest(OpenChestContext(scope.player(), 1)).join())
            val opened = System.nanoTime()
            scope.plugin.sessions.tick(opened + seconds(16))
            scope.plugin.sessions.tick(opened + seconds(40))
            assertEquals(1, scope.renewals.size, "The first renewal is still running")

            renewing.complete(LeaseRenewal(scope.fetches.toSet(), emptySet(), emptySet()))
            scope.plugin.sessions.tick(opened + seconds(40))
            assertEquals(2, scope.renewals.size)
            assertTrue(scope.saves.isEmpty())
        }
    }

    @Test
    fun `a chest whose lease is not renewed for three quarters of its lifetime is closed and saved`() {
        PluginTestScope().use { scope ->
            val owner = scope.player()
            val messages = messagesTo(owner)
            scope.onRenew = { CompletableFuture.completedFuture(LeaseRenewal(emptySet(), emptySet(), it)) }
            val beforeOpen = System.nanoTime()
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            val afterOpen = System.nanoTime()
            scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))

            // One quarter triggers a renewal attempt, which fails; before three quarters the chest stays open.
            scope.plugin.sessions.tick(beforeOpen + seconds(44))
            assertEquals(1, scope.renewals.size)
            assertTrue(scope.isViewing(owner))
            assertTrue(scope.saves.isEmpty())

            scope.plugin.sessions.tick(afterOpen + seconds(45))
            assertFalse(scope.isViewing(owner))
            assertArrayEquals(byteArrayOf(42), scope.saves.single().items[0])
            assertEquals(1, messages.size, "Unexpected messages: $messages")
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }

    @Test
    fun `a fetch that takes half the lease lifetime is released instead of opened`() {
        PluginTestScope().use { scope ->
            scope.plugin.timeoutSecond = ChestPlugin.MIN_LEASE_SECONDS
            val owner = scope.player()
            val messages = messagesTo(owner)
            val pending = CompletableFuture<List<SlotDAO>?>()
            scope.onFetch = { pending }

            val started = System.nanoTime()
            val opening = ChestCommand.openChest(OpenChestContext(owner, 1))
            val halfLeaseNanos = seconds(ChestPlugin.MIN_LEASE_SECONDS.toLong()) / 2
            while (System.nanoTime() - started < halfLeaseNanos + TimeUnit.MILLISECONDS.toNanos(100)) {
                Thread.sleep(50)
            }
            pending.complete(listOf(SlotDAO(0, 1, 1, byteArrayOf(42))))

            assertFalse(opening.join())
            assertFalse(scope.isViewing(owner))
            verify(owner, never()).openInventory(any(Inventory::class.java))
            assertEquals(scope.fetches, scope.releases)
            assertTrue(scope.saves.isEmpty())
            assertEquals(listOf(ChestSessions.OPEN_FAILED_MESSAGE), messages)
            assertTrue(scope.plugin.sessions.all.isEmpty())
        }
    }
    // endregion

    @Test
    fun `items outside the visible rows are stored back unchanged`() {
        PluginTestScope().use { scope ->
            scope.readStoredItems()
            scope.plugin.pluginConfig = scope.plugin.pluginConfig.copy(chestSizeRow = 1)
            val owner = scope.player()
            val given = givenTo(owner)
            val messages = messagesTo(owner)
            val stored = mapOf(-1 to byteArrayOf(1, 1), 0 to byteArrayOf(2, 2), 9 to byteArrayOf(3, 3))
            scope.onFetch = {
                CompletableFuture.completedFuture(stored.map { (slot, bytes) -> SlotDAO(slot, 1, 1, bytes) })
            }
            assertTrue(ChestCommand.openChest(OpenChestContext(owner, 1)).join())
            assertEquals(9, scope.inventories.single().contents.size)
            assertTrue("2 stored item(s)" in messages.single(), "Unexpected messages: $messages")

            scope.closeInventory(owner)
            val saved = scope.saves.single().items
            assertEquals(stored.keys, saved.keys)
            for ((slot, bytes) in stored) assertArrayEquals(bytes, saved[slot], "slot $slot")
            assertTrue(given.isEmpty(), "The items would exist twice")
        }
    }
}
