package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.StructureGrowEvent;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    private final RandomServerSpawn plugin;
    // Players whose spawn location was set at the spawn event and who have not joined yet, with the message they are owed
    private final ConcurrentHashMap<UUID, MoveKind> movedIds = new ConcurrentHashMap<>();

    public RSS_SpawnControlListeners(RandomServerSpawn plugin) {
        this.plugin = plugin;
    }

    // The words a log line uses for the step of the fallback order that placed a player
    private static String landingName(RSS_SpawnFunctions.Landing landing) {
        return landing.atOrigin() ? "the surface at the world origin" : "the world spawn";
    }

    // F3: the words a log line uses for the landing a Stand result put a player at (only called for WORLD_SPAWN and ORIGIN)
    private static String standName(RSS_SpawnFunctions.Stand stand) {
        return stand.step() == RSS_SpawnFunctions.StandStep.ORIGIN ? "the surface at the world origin" : "the world spawn";
    }

    // Says whether a block lies inside the protected zone of any saved spawn
    private static boolean blockInZone(Block block) {
        return functions.isProtected(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    // Says whether ANY of the given blocks lies inside a protected zone
    private static boolean anyBlockInZone(List<Block> blocks) {
        for (Block movedBlock : blocks) {
            if (blockInZone(movedBlock))
                return true;
        }
        return false;
    }

    // Says whether a planned block (a BlockState that is not placed yet) lies inside the protected zone of any saved spawn
    private static boolean stateInZone(BlockState state) {
        return functions.isProtected(state.getWorld(), state.getX(), state.getY(), state.getZ());
    }

    // Reads which way a piston block faces, or returns null when its block data says nothing about a direction
    private static BlockFace pistonFacing(Block piston) {
        return piston.getBlockData() instanceof Directional facing ? facing.getFacing() : null;
    }

    // Says whether a piston event would put anything into a protected zone: a block it moves, or the piston head itself
    private static boolean pistonEntersZone(BlockPistonEvent event, List<Block> moved, boolean extending) {
        if (anyBlockInZone(moved))
            return true;

        final Block piston = event.getBlock();
        final BlockFace facing = pistonFacing(piston);

        if (extending) {
            // The blocks and the head all travel the way the piston faces. getDirection() is the head direction for extend on every version,
            final BlockFace push = facing != null ? facing : event.getDirection();

            // Nothing to push: the head still enters the cell in front of the piston.
            if (moved.isEmpty())
                return blockInZone(piston.getRelative(push));

            for (Block block : moved) {
                if (blockInZone(block.getRelative(push)))
                    return true;
            }
            return false;
        }

        // Retracting: every pulled block moves one cell toward the piston, which is the opposite of the way the piston faces.
        if (facing != null) {
            final BlockFace pull = facing.getOppositeFace();
            for (Block block : moved) {
                if (blockInZone(block.getRelative(pull)))
                    return true;
            }
            return false;
        }

        // The facing could not be read, so check both neighbors along the event's axis, because either one can be the destination.
        final BlockFace along = event.getDirection();
        for (Block block : moved) {
            if (blockInZone(block.getRelative(along)) || blockInZone(block.getRelative(along.getOppositeFace())))
                return true;
        }
        return false;
    }

    // When a player joins the server, makes sure they have a valid saved spawn, and moves them to it when they have to be moved
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {

        final UUID joinId = event.getConnection().getProfile().getId();
        if (joinId == null)
            return;

        movedIds.remove(joinId);

        final Location where = event.getSpawnLocation();
        final boolean isNew = event.isNewPlayer();
        final boolean outsideNow = !isNew && where.getWorld() == serverWorld && borderGuard.snap().outside(where.getX(), where.getZ());

        RSS_DatabaseManager.PlayerData entry = spawnMap.get(joinId);
        final boolean valid = entry != null && !borderGuard.isStale(entry);

        if (!isNew && !outsideNow) {
            if (!valid)
                borderGuard.requestSpawn(joinId);
            return;
        }

        if (!valid) {
            entry = functions.assignSpawn(joinId, takeWaitMs);

            if (entry == null) {
                final RSS_SpawnFunctions.Landing landing = functions.borderFallback(where);
                if (landing != null) {
                    event.setSpawnLocation(landing.where());

                    // The join event sends the BORDER text
                    movedIds.put(joinId, MoveKind.BORDER);
                    plugin.getLogger().warning("RandomServerSpawn could not give player " + joinId + " a random spawn, and their location is outside the world border, so they were placed at " + landingName(landing) + " for this session. Nothing was saved, and their next join tries a random spawn again.");
                }
                return;
            }
        }

        event.setSpawnLocation(functions.toLocation(entry));

        movedIds.put(joinId, MoveKind.SPAWN);
    }

    // Tells the player once, when they join, that a random spawn was applied to them
    @EventHandler
    public void onPlayerFirstJoin(PlayerJoinEvent event) {
        final MoveKind kind = movedIds.remove(event.getPlayer().getUniqueId());

        if (kind == MoveKind.SPAWN)
            event.getPlayer().sendMessage(RSS_SpawnFunctions.msgSpawn);
        else if (kind == MoveKind.BORDER)
            event.getPlayer().sendMessage(RSS_SpawnFunctions.msgBorder);
    }

    // Clears a leftover mark when a player leaves
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        movedIds.remove(event.getPlayer().getUniqueId());
    }

    // F3: puts a respawning player where standSpot said, and logs when that is a fallback landing because no safe spot exists at or near their saved spawn.
    // Why the log: a landing is the world spawn or the world origin, which can be far from their spawn area, so an admin needs to see it happened. The saved spawn itself is never changed by a landing, and no message is sent to the player (the same rule as the border respawn override). A KEPT result is logged once inside standSpot.
    private void applyStand(PlayerRespawnEvent event, RSS_SpawnFunctions.Stand stand) {
        event.setRespawnLocation(stand.where());
        if (stand.isLanding())
            plugin.getLogger().warning("RandomServerSpawn found no safe spot at or near the saved spawn of player " + event.getPlayer().getUniqueId() + ", so they respawned at " + standName(stand) + " instead. That landing was not saved as their spawn.");
    }

    // Respawns the player at their own saved spawn when they have no usable bed or respawn anchor, and keeps every respawn inside the world border
    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        final Location spot = event.getRespawnLocation();
        if (spot.getWorld() != serverWorld)
            return;
        if ((event.isBedSpawn() || event.isAnchorSpawn()) && !borderGuard.snap().outside(spot.getX(), spot.getZ()))
            return;

        final UUID id = event.getPlayer().getUniqueId();
        final RSS_DatabaseManager.PlayerData ownSpawn = spawnMap.get(id);

        if (ownSpawn != null && !borderGuard.isStale(ownSpawn)) {
            // F3: standSpot replaces safeRespawn, so a hazard on the saved column no longer puts the player in the hazard.
            applyStand(event, functions.standSpot(ownSpawn));
            return;
        }

        final RSS_SpawnFunctions.SpawnPos cand = spawnPool.poll();
        if (cand != null) {
            final RSS_DatabaseManager.PlayerData fresh = functions.tryRegister(id, cand);
            if (fresh != null && !borderGuard.isStale(fresh)) {
                // Another thread registered this player first, so the candidate was not used and goes back to the pool.
                if (fresh.x() != cand.x() || fresh.y() != cand.y() || fresh.z() != cand.z())
                    spawnPool.giveBack(cand);
                // F3: the pooled spawn was checked when it was found, but the column can have changed since, so it goes through standSpot too and not straight to toLocation.
                applyStand(event, functions.standSpot(fresh));
                return;
            }
        }

        final RSS_SpawnFunctions.Landing landing = functions.borderFallback(event.getRespawnLocation());
        if (landing != null) {
            event.setRespawnLocation(landing.where());
            plugin.getLogger().warning("Respawn location of player " + event.getPlayer().getUniqueId() + " was outside the world border, so they respawned at " + landingName(landing) + " instead. Nothing was saved.");
        }
    }

    // If a block is destroyed by a player in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBlockDestroyedInSpawn(BlockBreakEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        event.getPlayer().sendMessage("You cannot destroy blocks here. This is a protected spawn!");
    }

    // If a block is placed by a player in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBlockPlacedInSpawn(BlockPlaceEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        event.getPlayer().sendMessage("You cannot place blocks here. This is a protected spawn!");
    }

    // If a block is changed by an entity in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (blockInZone(event.getBlock()))
            event.setCancelled(true);
    }

    // If a block is destroyed by an explosion in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onExplosionChangeBlock(EntityExplodeEvent event) {
        event.blockList().removeIf(RSS_SpawnControlListeners::blockInZone);
    }

    // If a block is moved by a piston in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onPistonPush(BlockPistonExtendEvent event) {
        if (pistonEntersZone(event, event.getBlocks(), true))
            event.setCancelled(true);
    }

    // If a block is moved by a piston in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onPistonPull(BlockPistonRetractEvent event) {
        if (pistonEntersZone(event, event.getBlocks(), false))
            event.setCancelled(true);
    }

    // If a player empties a bucket in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        event.getPlayer().sendMessage("You cannot empty a bucket here. This is a protected spawn!");
    }

    // If a player fills a bucket in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        event.getPlayer().sendMessage("You cannot fill a bucket here. This is a protected spawn!");
    }

    // If a liquid flows into the protected spawn from outside, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onFluidFlow(BlockFromToEvent event) {
        if (!blockInZone(event.getToBlock()))
            return;

        if (blockInZone(event.getBlock()))
            return;

        event.setCancelled(true);
    }

    // If a block-sourced explosion (a respawn anchor, a bed in the Nether or the End) would destroy blocks in the protected spawn, keep those blocks
    @EventHandler(ignoreCancelled = true)
    public void onBlockExplosion(BlockExplodeEvent event) {
        event.blockList().removeIf(RSS_SpawnControlListeners::blockInZone);
    }

    // If a growing tree or mushroom would place blocks in the protected spawn, drop those blocks from the growth
    @EventHandler(ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        event.getBlocks().removeIf(RSS_SpawnControlListeners::stateInZone);
    }

    // If a dispenser or dropper would act on a cell in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent event) {
        final Block dispenser = event.getBlock();

        if (!(dispenser.getBlockData() instanceof Directional facing))
            return;

        if (blockInZone(dispenser.getRelative(facing.getFacing())))
            event.setCancelled(true);
    }

    // If a block in the protected spawn would burn down, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        if (blockInZone(event.getBlock()))
            event.setCancelled(true);
    }

    // If fire would be lit in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        // The igniter is null for fire that nobody lit.
        final Player igniter = event.getPlayer();
        if (igniter != null && igniter.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        if (igniter != null)
            igniter.sendMessage("You cannot light fires here. This is a protected spawn!");
    }

    // Which message a moved player gets when they join
    private enum MoveKind {SPAWN, BORDER}
}
