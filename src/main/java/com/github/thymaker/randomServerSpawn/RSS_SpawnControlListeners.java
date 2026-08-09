package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    // When a player joins the server
    // TODO: Rename variables and add comments
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {
        // Upon first join
        players = serverWorld.getPlayers();

        for (Player currentPlayer : players) {
            if (currentPlayer.getName().equals(event.getConnection().getProfile().getName())) {
                player = currentPlayer;
                break;
            }
        }
        if (event.isNewPlayer()) {
            // Run code for first-time join here
            player.sendMessage("Welcome to the server for the first time!");

            // Sets the player's spawn if they are new
            functions.generateXYSpawnCoords();
            functions.findOriginSpawn();

            event.setSpawnLocation(safeBlockLocation);

        }
    }

    // TODO: Create event for when a player dies and no respawn point is found
    // TODO: Check if a player does not have a bed or respawn anchor - Part of listener class
    // TODO: If coordinates are safe, respawn the player there

    // TODO: Use block place and block destroy event listeners and check if a player is within a spawn coordinate and prevent them from building there
}
