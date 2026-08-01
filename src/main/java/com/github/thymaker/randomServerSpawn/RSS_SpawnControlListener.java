package com.github.thymaker.randomServerSpawn;

import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListener implements Listener {

    // When a player joins the server
    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {

        player = event.getPlayer();

        // Upon first join
        if (!player.hasPlayedBefore()) {
            // Run code for first-time join here
            player.sendMessage("Welcome to the server for the first time!");

            // TODO: Either return true when a player joins for the 1st time or contain the logic and methods for moving spawn point (should use Functions class)
        }
    }

    // TODO: Create event for when a player dies and no respawn point is found (should use Functions class)
}
