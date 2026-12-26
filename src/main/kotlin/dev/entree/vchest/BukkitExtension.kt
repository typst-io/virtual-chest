package dev.entree.vchest

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.scheduler.BukkitRunnable
import org.bukkit.scheduler.BukkitTask
import java.util.concurrent.CompletableFuture
import java.util.function.Supplier


fun Plugin.runTask(delay: Long = 0, runnable: () -> Unit): BukkitTask {
    return object : BukkitRunnable() {
        override fun run() = runnable()
    }.runTaskLater(this, delay)
}

fun Plugin.runTaskAsync(delay: Long = 0, runnable: () -> Unit): BukkitTask {
    return object : BukkitRunnable() {
        override fun run() = runnable()
    }.runTaskLaterAsynchronously(this, delay)
}

/**
 * Runs [supplier] off the main thread; a caller on another thread runs it directly.
 *
 * The future fails if the work cannot be scheduled, for example because the plugin is disabled.
 */
fun <A> Plugin.futureTaskAsync(delay: Long = 0, supplier: Supplier<A>): CompletableFuture<A> {
    val future = CompletableFuture<A>()
    val work: () -> Unit = {
        try {
            future.complete(supplier.get())
        } catch (ex: Throwable) {
            future.completeExceptionally(ex)
        }
    }
    if (!Bukkit.isPrimaryThread()) {
        work()
    } else if (!isEnabled) {
        future.completeExceptionally(IllegalStateException("The plugin $name is disabled"))
    } else {
        try {
            runTaskAsync(delay, work)
        } catch (ex: Throwable) {
            future.completeExceptionally(ex)
        }
    }
    return future
}

fun Player.giveItemOrDrop(item: ItemStack) {
    inventory.addItem(item).forEach { (_, v) ->
        world.dropItem(eyeLocation, v)
    }
}
