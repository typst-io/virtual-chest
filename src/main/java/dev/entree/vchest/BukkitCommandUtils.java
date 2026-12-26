package dev.entree.vchest;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.server.ServerCommandEvent;

public class BukkitCommandUtils {
    public static ServerCommandEvent executeConsole(String cmd) {
        ServerCommandEvent event = new ServerCommandEvent(Bukkit.getConsoleSender(), withoutSlash(cmd));
        Bukkit.getPluginManager().callEvent(event);
        if (!event.isCancelled()) {
            Bukkit.dispatchCommand(event.getSender(), withoutSlash(event.getCommand()));
        }
        return event;
    }

    public static PlayerCommandPreprocessEvent executePlayer(Player player, String cmd) {
        PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(player, "/" + withoutSlash(cmd));
        Bukkit.getPluginManager().callEvent(event);
        if (!event.isCancelled()) {
            event.getPlayer().performCommand(withoutSlash(event.getMessage()));
        }
        return event;
    }

    private static String withoutSlash(String cmd) {
        return cmd.startsWith("/") ? cmd.substring(1) : cmd;
    }
}
