package dev.entree.vchest.inventory

import dev.entree.vchest.chestPlugin
import dev.entree.vchest.session.ChestSession
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin

object InventoryEngine : Listener {
    // Last, so that changes made by other listeners are saved too.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(e: InventoryCloseEvent) {
        val holder = e.inventory.holder as? ChestInventoryHolder ?: return
        chestPlugin.sessions.onInventoryClosed(holder.session, e.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(e: PlayerQuitEvent) {
        chestPlugin.sessions.onQuit(e.player.uniqueId)
    }

    fun register(plugin: Plugin) {
        Bukkit.getPluginManager().registerEvents(InventoryEngine, plugin)
    }

    /** All slots of [items] must fit in [row] rows. */
    @Suppress("DEPRECATION")
    fun createChest(
        session: ChestSession,
        title: String,
        row: Int,
        items: Map<Int, ItemStack>,
    ): Inventory {
        val inv = ChestInventoryHolder(session) { holder ->
            Bukkit.createInventory(holder, row * 9, title)
        }.getInventory()
        for ((slot, item) in items) {
            inv.setItem(slot, item)
        }
        return inv
    }
}
