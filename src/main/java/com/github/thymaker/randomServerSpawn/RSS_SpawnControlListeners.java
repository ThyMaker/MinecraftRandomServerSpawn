package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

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
            // F5: tryAssign logs nothing when it finds no spawn, so this handler is the one place that reports a failed search. The old wrapper (removed from RSS_SpawnFunctions) logged its own warning and this handler logged a second one when a landing was used, so a fallback join wrote two lines, and a failed join with no landing was recorded only by the wrapper's line.
            entry = functions.tryAssign(joinId, takeWaitMs);

            if (entry == null) {
                final RSS_SpawnFunctions.Landing landing = functions.borderFallback(where);
                if (landing != null) {
                    event.setSpawnLocation(landing.where());

                    // The join event sends the BORDER text
                    movedIds.put(joinId, MoveKind.BORDER);
                }

                // F5: exactly one warning for every failed search, whether or not a landing was used, so the console shows one line per failed join and it says what happened to the player. The landing only lasts for this session, nothing is saved, and the next join searches again.
                // This handler runs on the async login thread, so it stays free of world API: the landing was measured on the main thread and is only read here, and the logger is thread safe.
                plugin.getLogger().warning("RandomServerSpawn could not give player " + joinId + " a random spawn within " + takeWaitMs + " ms because the spawn pool had no free safe spot ready, so nothing was saved. " + (landing != null ? "Their location is outside the world border, so they were placed at " + landingName(landing) + " for this session. " : "They keep the location the server chose for them (the default spawn for a new player, where they logged out for a returning player) for this session. ") + "Their next join tries a random spawn again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
                return;
            }
        }

        event.setSpawnLocation(functions.toLocation(entry));

        movedIds.put(joinId, MoveKind.SPAWN);
    }

    // Tells the player once, when they join, that a random spawn was applied to them
    // F2: a SPAWN join no longer greets at once. The saved spot is checked first (settleSpawn, one tick later) and the greeting follows the final position. A BORDER join is a landing at the world spawn or the world origin and not a saved spot, so it is announced at once as before.
    // Why one tick later and not here: the async join handler runs off the main thread and must never read blocks, and this event is the first place on the main thread. Waiting one tick lets the player be fully in the world before a teleportAsync is started for them (a real-server check confirms the player's location is still the saved spot at that tick).
    @EventHandler
    public void onPlayerFirstJoin(PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        final MoveKind kind = movedIds.remove(player.getUniqueId());

        if (kind == MoveKind.SPAWN) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> settleSpawn(player));
            } catch (RuntimeException e) {
                // The scheduler refuses new tasks when the plugin was disabled meanwhile. The player was still moved to their saved spawn, so they are greeted at once and the check is skipped.
                player.sendMessage(RSS_SpawnFunctions.msgSpawn);
            }
        } else if (kind == MoveKind.BORDER)
            player.sendMessage(RSS_SpawnFunctions.msgBorder);
    }

    // F2: runs on the main thread one tick after a SPAWN join. Looks at the saved spot the player was just put at, nudges them once to a safe spot if it is no longer safe (a block was placed on it, a hazard formed, the grass died), and greets them.
    // Why: join used to trust the saved spot, so a player could be placed inside a block. Only the respawn handler checked it. The async join handler cannot read blocks, so the check is done here, on the main thread, after the move.
    // The player is checked only if they are still in the saved column. Another plugin may have moved them in the last tick, and teleporting them back toward the saved spot would undo that. A stale or missing entry (the border changed again in the meantime) is not checked either, because standSpot assumes the saved column is inside the border. Both cases just get the greeting.
    // The nudge is never checked again, so a player is teleported at most once here.
    private void settleSpawn(Player player) {
        try {
            if (!player.isOnline())
                return;

            final RSS_DatabaseManager.PlayerData entry = spawnMap.get(player.getUniqueId());
            if (entry == null || borderGuard.isStale(entry) || !functions.isAtColumn(player.getLocation(), entry)) {
                player.sendMessage(RSS_SpawnFunctions.msgSpawn);
                return;
            }

            final RSS_SpawnFunctions.Stand stand = functions.standSpot(entry);
            switch (stand.step()) {
                // The column top or a nearby column is still the player's own spawn area, so they are told as usual, after the move.
                case COLUMN, NEARBY -> nudge(player, stand.where(), true);
                // A landing is the world spawn or the world origin and not their spawn area, so no message (like the respawn override) and one warning for the admin. The landing is not saved as their spawn.
                case WORLD_SPAWN, ORIGIN -> {
                    plugin.getLogger().warning("RandomServerSpawn found no safe spot at or near the saved spawn of player " + player.getUniqueId() + " at join, so it moved them to " + standName(stand) + " instead. That landing was not saved as their spawn.");
                    nudge(player, stand.where(), false);
                }
                // SAVED: the spot is fine. KEPT: nothing better exists (standSpot logged it once), so they stay at the saved spot.
                default -> player.sendMessage(RSS_SpawnFunctions.msgSpawn);
            }
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not check the saved spawn of a player who just joined. They stay where they were put.", e);
        }
    }

    // F2: teleports a joined player once to a corrected spot. When greet is set the SPAWN text follows the completion of the teleport, so it is said after the final position and not before.
    // The text is also sent when the teleport fails, throws or is cancelled by another plugin: the player is then at their saved spawn, which is still where the text says they were put. The completion callback may run off the main thread, so the message is handed to the main thread.
    private void nudge(Player player, Location target, boolean greet) {
        final CompletableFuture<Boolean> done;
        try {
            done = player.teleportAsync(target);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "RandomServerSpawn could not move player " + player.getUniqueId() + " to a safe spot next to their saved spawn. They stay where they were put.", e);
            if (greet)
                player.sendMessage(RSS_SpawnFunctions.msgSpawn);
            return;
        }

        done.whenComplete((ok, err) -> {
            if (err != null)
                plugin.getLogger().log(Level.WARNING, "RandomServerSpawn's teleport to a safe spot next to the saved spawn of player " + player.getUniqueId() + " failed. They stay where they were put.", err);
            if (greet)
                onMain(() -> {
                    if (player.isOnline())
                        player.sendMessage(RSS_SpawnFunctions.msgSpawn);
                });
        });
    }

    // F2: runs a task on the main thread: directly when already there, otherwise through the scheduler. A refusal (the plugin was disabled) drops the task, because nothing is left to do on a server that is stopping.
    private void onMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (RuntimeException e) {
            // The plugin was disabled
        }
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

    // F4: if a block would FORM in a protected spawn, cancel it.
    // What forms: snow settling, water freezing into ice, concrete powder hardening, cobblestone or basalt appearing where lava meets water, and (because EntityBlockFormEvent shares this handler list) frost walker ice and a snow golem's trail.
    // Why: the ground in and around a saved spawn must not change on its own. The handlers above already stop players, so only a player with the bypass permission can change it by hand.
    // BlockSpreadEvent extends BlockFormEvent but declares its own handler list, so it is NOT delivered here and has its own handler below.
    // No message and no bypass check: these events have no player behind them, like the explosion and piston handlers above.
    @EventHandler(ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent event) {
        if (blockInZone(event.getBlock()))
            event.setCancelled(true);
    }

    // F4: if a block would SPREAD into a protected spawn from outside it, cancel it.
    // What spreads: grass and mycelium, mushrooms, vines and fire, among others. getBlock() is the block that would be replaced and getSource() is the block it spreads from.
    // Why only from outside: a spread from inside the zone to inside the zone is allowed, so grass can still spread across a zone (for example over dirt that an admin exposed), and the only thing stopped is the outside world growing into the zone.
    // Why a handler of its own: onBlockForm never receives a BlockSpreadEvent (see above). No message and no bypass check, because there is no player behind the event.
    @EventHandler(ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        if (blockInZone(event.getBlock()) && !blockInZone(event.getSource()))
            event.setCancelled(true);
    }

    // F4: if a block in a protected spawn would FADE, melt or disappear, cancel it, except fire.
    // What fades: snow and ice melting, grass dying to dirt under a block, coral drying out, turtle eggs bursting, and fire burning out.
    // Why protect it: grass that dies to dirt would stop being a safe block under a saved spawn, and the zone should not change on its own.
    // Why fire is exempt: a player with the bypass permission can still light a fire inside a zone, and cancelling the fade of that fire would stop it from ever burning out. Fire that nobody lit is already cancelled by onBlockIgnite and onBlockBurn.
    // getBlock() is the block as it is NOW and getNewState() is the block that would replace it, so reading getBlock() is what sees FIRE for a fire that burns out.
    // No message and no bypass check, because there is no player behind the event. Leaf decay is a separate event (LeavesDecayEvent) and is deliberately not handled.
    @EventHandler(ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        final Material type = event.getBlock().getType();
        if (type == Material.FIRE || type == Material.SOUL_FIRE)
            return;

        event.setCancelled(true);
    }

    // Which message a moved player gets when they join
    private enum MoveKind {SPAWN, BORDER}
}
