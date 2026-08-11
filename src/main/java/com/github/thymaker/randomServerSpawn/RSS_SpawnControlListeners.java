package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    // When a player joins the server
    // TODO: Rename variables and add comments
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {

        boolean playerFound = false;
        playerID = event.getConnection().getProfile().getId();

        if (!playerDataList.isEmpty()) {
            for (RSS_DatabaseManager.PlayerData currentPlayerData : playerDataList) {
                Bukkit.getServer().getConsoleSender().sendMessage("Checking database ID: [" + currentPlayerData.playerDataID + "] against current Player ID: [" + playerID + "]");

                if (currentPlayerData.playerDataID != null && currentPlayerData.playerDataID.equals(playerID)) {
                    playerFound = true;

                    Bukkit.getServer().getConsoleSender().sendMessage("OLD PLAYER!");

                    if (event.isNewPlayer()) {
                        safeBlockLocation = new Location(serverWorld, currentPlayerData.playerDataX, currentPlayerData.playerDataY + 1, currentPlayerData.playerDataZ);
                        event.setSpawnLocation(safeBlockLocation);
                    }
                    break;
                }
            }
        }

        if (!playerFound) {
            // Run code for first-time join here

            functions.generateXYSpawnCoords();
            functions.findOriginSpawn();

            safeBlockLocation = new Location(serverWorld, x, y + 1, z);
            event.setSpawnLocation(safeBlockLocation);

            databaseManager.addPlayerData();

            Bukkit.getServer().getConsoleSender().sendMessage("NEW PLAYER!");
        }
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        if (!event.isBedSpawn() && !event.isAnchorSpawn()) {
            for (RSS_DatabaseManager.PlayerData currentPlayerData : playerDataList) {
                safeBlockLocation = new Location(serverWorld, currentPlayerData.playerDataX, currentPlayerData.playerDataY + 1, currentPlayerData.playerDataZ);
                event.setRespawnLocation(safeBlockLocation);
            }
        }
    }

    // TODO: Make event check for respawn anchor or bed before teleport
    @EventHandler
    public void onPlayerLeaveEnd(PlayerChangedWorldEvent event) {
        World worldLeft = event.getFrom();

        if (worldLeft.getEnvironment() == World.Environment.THE_END) {
            for (RSS_DatabaseManager.PlayerData currentPlayerData : playerDataList) {
                safeBlockLocation = new Location(serverWorld, currentPlayerData.playerDataX, currentPlayerData.playerDataY + 1, currentPlayerData.playerDataZ);
                event.getPlayer().teleportAsync(safeBlockLocation);
            }
        }
    }

    @EventHandler
    public void onBlockDestroyedInSpawn(BlockBreakEvent event) {
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);
            Location blockLocation = event.getBlock().getLocation();

            int spawnProtectionRadius = 16;

            if (blockLocation.getWorld() != spawnLocation.getWorld())
                return;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                event.setCancelled(true);
                event.getPlayer().sendMessage("You cannot destroy blocks here. This is a protected spawn!");
            }
        }
    }

    @EventHandler
    public void onBlockPlacedInSpawn(BlockPlaceEvent event) {
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);
            Location blockLocation = event.getBlock().getLocation();

            int spawnProtectionRadius = 16;

            if (blockLocation.getWorld() != spawnLocation.getWorld())
                return;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                event.setCancelled(true);
                event.getPlayer().sendMessage("You cannot place blocks here. This is a protected spawn!");
            }
        }
    }

    @EventHandler
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);
            Location blockLocation = event.getBlock().getLocation();

            int spawnProtectionRadius = 16;

            if (blockLocation.getWorld() != spawnLocation.getWorld())
                return;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius)
                event.setCancelled(true);
        }
    }

    // TODO: Change blockLocation from being set to the entity location to instead loop through all blocks in a for each loop and check if their location is within the protuction bounds
    @EventHandler
    public void onExplosionChangeBlock(EntityExplodeEvent event) {
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);
            Location blockLocation = event.getLocation();

            int spawnProtectionRadius = 16;

            if (blockLocation.getWorld() != spawnLocation.getWorld())
                return;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius)
                event.blockList().clear();
        }
    }

    // TODO: Create event listeners using BlockPistonExtendEvent and BlockPistonExtractEvent using the same looping logic for a list of affected blocks that the explosion listener uses to prevent piston greifing 
}
