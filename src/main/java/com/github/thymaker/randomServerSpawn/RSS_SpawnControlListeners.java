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
import java.util.UUID;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    private final RandomServerSpawn plugin;

    public RSS_SpawnControlListeners (RandomServerSpawn plugin) {
        this.plugin = plugin;
    }

    // When a player joins the server, sets their default spawn if they joined for the first time
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {

        // B3: the static playerID is gone (bug #3). The id stays a local; the entry that gets saved is built from it below and handed to the async task, so no shared field carries it between this handler and the save.
        final UUID joinId = event.getConnection().getProfile().getId();

        // B2: direct lookup in the concurrent spawnMap replaces the loop over the list (bug #4). get() throws NullPointerException for a null key, so a missing profile id is treated as not found, which is what the old loop did because it never matched a null id. The full null-id guard arrives in B4.
        final RSS_DatabaseManager.PlayerData savedSpawn = (joinId == null) ? null : spawnMap.get(joinId);
        final boolean playerFound = savedSpawn != null;

        if (playerFound) {

            if (event.isNewPlayer()) {
                // B2: placed through toLocation() so a saved spawn is the same block centre as every respawn.
                event.setSpawnLocation(functions.toLocation(savedSpawn));
            }
        }

        if (!playerFound) {

            // B3: findOriginSpawn() now draws its own first x and z and returns the result as a local SpawnPos, so the separate generateXYSpawnCoords() call that used to sit here is gone and no static is written (bug #3).
            final RSS_SpawnFunctions.SpawnPos foundPos = functions.findOriginSpawn();

            // B3: build the entry once. This one object places the player (toLocation: block centre, y+1, as in B2) and is also the one saved below, so the first join, the db row and every later respawn still agree (bug #12). A null joinId is allowed through here exactly as before: addPlayerData skips it with a warning, and B4 adds the proper guard in this handler.
            final RSS_DatabaseManager.PlayerData newData = new RSS_DatabaseManager.PlayerData(joinId, foundPos.x(), foundPos.y(), foundPos.z());
            event.setSpawnLocation(functions.toLocation(newData));

            // B3: the async task carries its own entry (bug #3). Before, it read the shared statics when it finally ran, about one tick later, so a second new player joining in that window overwrote them and the first player was never saved. It is still a Bukkit async task here; S2 replaces it with the plugin's own writer thread.
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> databaseManager.addPlayerData(newData));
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
            // B2: loop over the concurrent spawnMap. Bug #1 is deliberately still here: there is no comparison with the respawning player's UUID, so the first entry is used for everyone. B4 replaces this with a lookup by UUID. Until then the first entry is whichever the map yields first, not the first registered player.
            for (RSS_DatabaseManager.PlayerData currentPlayerData : spawnMap.values()) {
                {
                    event.setRespawnLocation(functions.toLocation(currentPlayerData));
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
            // B2: loop over the concurrent spawnMap and build the Location through toLocation(). It is a local variable now instead of the shared safeBlockLocation static. The reference comparison below is still never true (review item #21); the whole handler is deleted in B4.
            for (RSS_DatabaseManager.PlayerData currentPlayerData : spawnMap.values()) {
                Location spawnSpot = functions.toLocation(currentPlayerData);
                if (event.getPlayer().getRespawnLocation() == spawnSpot) {
                    event.getPlayer().teleportAsync(spawnSpot);
                    break;
                }
            }
        }
    }

    // If a block is destroyed by a player in the protected spawn, cancel it
    @EventHandler
    public void onBlockDestroyedInSpawn(BlockBreakEvent event) {
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list, so a concurrent add can no longer make this loop throw and skip the protection. x(), y() and z() are the record accessors of the saved block. B9 replaces these copied loops with one helper.
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());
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
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list, so a concurrent add can no longer make this loop throw and skip the protection. x(), y() and z() are the record accessors of the saved block. B9 replaces these copied loops with one helper.
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());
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
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list, so a concurrent add can no longer make this loop throw and skip the protection. x(), y() and z() are the record accessors of the saved block. B9 replaces these copied loops with one helper.
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());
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
            // B2: read the concurrent spawnMap (bug #4) instead of the plain list, so a concurrent add can no longer make this loop throw and skip the protection. x(), y() and z() are the record accessors of the saved block. B9 replaces these copied loops with one helper.
            for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
                Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());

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
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list, so a concurrent add can no longer make this loop throw and skip the protection. x(), y() and z() are the record accessors of the saved block. B9 replaces these copied loops with one helper.
        outerLoop:
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());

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
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list, so a concurrent add can no longer make this loop throw and skip the protection. x(), y() and z() are the record accessors of the saved block. B9 replaces these copied loops with one helper.
        outerLoop:
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());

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
