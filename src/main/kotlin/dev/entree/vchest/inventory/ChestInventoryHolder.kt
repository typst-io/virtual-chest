package dev.entree.vchest.inventory

import dev.entree.vchest.session.ChestSession
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder

/** Marks an inventory as the GUI of [session]. [create] receives the holder, as Bukkit requires. */
class ChestInventoryHolder(
    val session: ChestSession,
    create: (InventoryHolder) -> Inventory,
) : InventoryHolder {
    private val inv: Inventory = create(this)

    override fun getInventory(): Inventory {
        return inv
    }
}
