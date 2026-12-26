package dev.entree.vchest.papi

import me.clip.placeholderapi.PlaceholderAPI
import org.bukkit.Bukkit
import org.bukkit.entity.Player

object PlaceholderExtension {
    /** Returns [xs] unchanged if PlaceholderAPI, which is an optional dependency, is not available. */
    fun parse(p: Player?, xs: String): String {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return xs
        return PlaceholderAPI.setPlaceholders(p, xs)
    }
}
