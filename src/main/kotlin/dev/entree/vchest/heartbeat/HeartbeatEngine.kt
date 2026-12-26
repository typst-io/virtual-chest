package dev.entree.vchest.heartbeat

import dev.entree.vchest.ChestPlugin
import org.bukkit.scheduler.BukkitRunnable
import org.bukkit.scheduler.BukkitTask

object HeartbeatEngine {
    private var task: BukkitTask? = null

    fun register(plugin: ChestPlugin) {
        cancel()
        task = object : BukkitRunnable() {
            override fun run() {
                plugin.sessions.tick()
            }
        }.runTaskTimer(plugin, 1L, 1L)
    }

    fun cancel() {
        task?.cancel()
        task = null
    }
}
