package com.github.thymaker.randomServerSpawn;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

public class RSS_SpawnControlListener implements Listener {

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {

        Player player = event.getPlayer();

        if (!player.hasPlayedBefore()) {
            // Run code for first-time join here
            player.sendMessage("Welcome to the server for the first time!");

            // TODO: Either return true when a player joins for the 1st time or contain the logic and methods for moving spawn point
        }
    }

    // TODO: Create event for when a player dies and no respawn point is found
}
