package dev.entree.vchest.dbms

import dev.entree.vchest.chestPlugin
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.Plugin
import java.util.logging.Level

object SQLEngine : Listener {
    @EventHandler
    fun onJoin(e: PlayerJoinEvent) {
        val uuid = e.player.uniqueId
        val logger = chestPlugin.logger
        chestPlugin.repository.getOrCreatePlayer(uuid, e.player.name).whenComplete { _, ex ->
            if (ex != null) {
                logger.log(Level.WARNING, "Failed to store the player $uuid", ex)
            }
        }
    }

    fun register(plugin: Plugin) {
        Bukkit.getPluginManager().registerEvents(SQLEngine, plugin)
    }
}
