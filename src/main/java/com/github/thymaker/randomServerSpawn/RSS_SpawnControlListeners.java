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
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

import java.util.List;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    private final RandomServerSpawn plugin;

    public RSS_SpawnControlListeners (RandomServerSpawn plugin) {
        this.plugin = plugin;
    }

    // When a player joins the server, sets their default spawn if they joined for the first time
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {

        boolean playerFound = false;
        playerID = event.getConnection().getProfile().getId();

        if (!playerDataList.isEmpty()) {
            for (RSS_DatabaseManager.PlayerData currentPlayerData : playerDataList) {

                if (currentPlayerData.playerDataID != null && currentPlayerData.playerDataID.equals(playerID)) {
                    playerFound = true;

                    if (event.isNewPlayer()) {
                        safeBlockLocation = new Location(serverWorld, currentPlayerData.playerDataX, currentPlayerData.playerDataY + 1, currentPlayerData.playerDataZ);
                        event.setSpawnLocation(safeBlockLocation);
                    }
                    break;
                }
            }
        }

        if (!playerFound) {

            functions.generateXYSpawnCoords();
            functions.findOriginSpawn();

            safeBlockLocation = new Location(serverWorld, x, y + 1, z);
            event.setSpawnLocation(safeBlockLocation);

            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> databaseManager.addPlayerData());
        }
    }

    // Sends the player a message when they join for the first time
    @EventHandler
    public void onPlayerFirstJoin(PlayerJoinEvent event) {
        if (!event.getPlayer().hasPlayedBefore())
            event.getPlayer().sendMessage("Your have been spawned at a random location. You will spawn here by default when you do not have a bed or respawn anchor.");

    }

    // Respawns the player at their default spawn if they do not have a valid bed or respawn anchor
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

    // Spawns the player at their default spawn when they leave The End if they do not have a valid bed or respawn anchor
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

    // If a block is destroyed by a player in the protected spawn, cancel it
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

    // If a block is placed by a player in the protected spawn, cancel it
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

    // If a block is changed by an entity in the protected spawn, cancel it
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

    // If a block is destroyed by an explosion in the protected spawn, cancel it
    @EventHandler
    public void onExplosionChangeBlock(EntityExplodeEvent event) {
        List<Block> blockList = event.blockList();
        blockList.removeIf(explodedBlock -> {
            for (RSS_DatabaseManager.PlayerData playerCoords : playerDataList) {
                Location spawnLocation = new Location(serverWorld, playerCoords.playerDataX, playerCoords.playerDataY, playerCoords.playerDataZ);

                int spawnProtectionRadius = 16;

                if (explodedBlock.getWorld() != spawnLocation.getWorld())
                    continue;

                if (explodedBlock.getX() < spawnLocation.getX() + spawnProtectionRadius && explodedBlock.getX() > spawnLocation.getX() - spawnProtectionRadius && explodedBlock.getY() < spawnLocation.getY() + spawnProtectionRadius && explodedBlock.getY() > spawnLocation.getY() - spawnProtectionRadius && explodedBlock.getZ() < spawnLocation.getZ() + spawnProtectionRadius && explodedBlock.getZ() > spawnLocation.getZ() - spawnProtectionRadius)
                    return true;
            }
            return false;
        });
    }

    // If a block is moved by a piston in the protected spawn, cancel it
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

    // If a block is moved by a piston in the protected spawn, cancel it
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
