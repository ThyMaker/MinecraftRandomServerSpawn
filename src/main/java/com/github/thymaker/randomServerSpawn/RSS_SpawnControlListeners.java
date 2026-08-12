package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import java.util.List;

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
                {
                    event.setRespawnLocation(safeBlockLocation);
                    break;
                }
            }
        }
    }

    @EventHandler
    public void onPlayerLeaveEnd(PlayerChangedWorldEvent event) {
        World worldLeft = event.getFrom();

        if (worldLeft.getEnvironment() == World.Environment.THE_END) {
            for (RSS_DatabaseManager.PlayerData currentPlayerData : playerDataList) {
                safeBlockLocation = new Location(serverWorld, currentPlayerData.playerDataX, currentPlayerData.playerDataY + 1, currentPlayerData.playerDataZ);
                if (event.getPlayer().getRespawnLocation() == safeBlockLocation) {
                    event.getPlayer().teleportAsync(safeBlockLocation);
                    break;
                }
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
                continue;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                event.setCancelled(true);
                event.getPlayer().sendMessage("You cannot destroy blocks here. This is a protected spawn!");
                break;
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
                continue;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                event.setCancelled(true);
                event.getPlayer().sendMessage("You cannot place blocks here. This is a protected spawn!");
                break;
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
                continue;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                event.setCancelled(true);
                break;
            }
        }
    }

    @EventHandler
    public void onExplosionChangeBlock(EntityExplodeEvent event) {
        List<Block> blockList = event.blockList();
        outerLoop:
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);

            for (Block explodedBlock : blockList) {
                int spawnProtectionRadius = 16;

                if (explodedBlock.getWorld() != spawnLocation.getWorld())
                    continue;

                if (explodedBlock.getX() < spawnLocation.getX() + spawnProtectionRadius && explodedBlock.getX() > spawnLocation.getX() - spawnProtectionRadius && explodedBlock.getY() < spawnLocation.getY() + spawnProtectionRadius && explodedBlock.getY() > spawnLocation.getY() - spawnProtectionRadius && explodedBlock.getZ() < spawnLocation.getZ() + spawnProtectionRadius && explodedBlock.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                    event.setCancelled(true);
                    break outerLoop;
                }
            }
        }
    }

    // TODO: Create event listeners using BlockPistonExtendEvent and BlockPistonExtractEvent using the same looping logic for a list of affected blocks that the explosion listener uses to prevent piston greifing
    @EventHandler
    public void onPistonPush(BlockPistonExtendEvent event) {
        List<Block> blockList = event.getBlocks();
        outerLoop:
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);

            for (Block pistonBlock : blockList) {
                int spawnProtectionRadius = 16;

                if (pistonBlock.getWorld() != spawnLocation.getWorld())
                    continue;

                if (pistonBlock.getX() < spawnLocation.getX() + spawnProtectionRadius && pistonBlock.getX() > spawnLocation.getX() - spawnProtectionRadius && pistonBlock.getY() < spawnLocation.getY() + spawnProtectionRadius && pistonBlock.getY() > spawnLocation.getY() - spawnProtectionRadius && pistonBlock.getZ() < spawnLocation.getZ() + spawnProtectionRadius && pistonBlock.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                    event.setCancelled(true);
                    break outerLoop;
                }
            }
        }
    }

    @EventHandler
    public void onPistonPull(BlockPistonRetractEvent event) {
        List<Block> blockList = event.getBlocks();
        outerLoop:
        for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
            Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);

            for (Block pistonBlock : blockList) {
                int spawnProtectionRadius = 16;

                if (pistonBlock.getWorld() != spawnLocation.getWorld())
                    continue;

                if (pistonBlock.getX() < spawnLocation.getX() + spawnProtectionRadius && pistonBlock.getX() > spawnLocation.getX() - spawnProtectionRadius && pistonBlock.getY() < spawnLocation.getY() + spawnProtectionRadius && pistonBlock.getY() > spawnLocation.getY() - spawnProtectionRadius && pistonBlock.getZ() < spawnLocation.getZ() + spawnProtectionRadius && pistonBlock.getZ() > spawnLocation.getZ() - spawnProtectionRadius) {
                    event.setCancelled(true);
                    break outerLoop;
                }
            }
        }
    }
}
