package com.github.thymaker.randomServerSpawn;

// B10: imports added for the protection gap handlers below: BlockFace, BlockState and Directional (piston and dispenser directions, planned tree blocks), Player (the igniter of a fire), and the bucket, fluid, explosion, growth, dispenser, burn and ignite events plus the shared BlockPistonEvent base class.
// B4: imports changed with the code. Bukkit (the scheduler call moved into RSS_SpawnFunctions.assignSpawn), World and PlayerChangedWorldEvent (only the deleted onPlayerLeaveEnd used them) are removed. PlayerQuitEvent (the new quit handler) and ConcurrentHashMap (movedIds) are added.
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.StructureGrowEvent;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    // B4: no listener uses this field any more, because the async save moved into RSS_SpawnFunctions.assignSpawn. It is kept because the constructor is called from RandomServerSpawn, which this task does not change.
    private final RandomServerSpawn plugin;

    // Which message a moved player gets when they join (decision D7)
    // B4: SPAWN is used from this task on. BORDER is only used from B12 (a temporary landing after a world border change), and is declared now so the enum does not change shape later.
    private enum MoveKind { SPAWN, BORDER }

    // Players whose spawn location was set at the spawn event and who have not joined yet, with the message they are owed
    // B4: new. The spawn event runs on the async login thread and the join event on the main thread, so this is a ConcurrentHashMap. An entry is written when a random spawn is applied and removed by the join event (which sends the message), by the quit event, or by the same player's next spawn event, so it cannot outlive a session by more than one aborted join.
    private final ConcurrentHashMap<UUID, MoveKind> movedIds = new ConcurrentHashMap<>();

    public RSS_SpawnControlListeners (RandomServerSpawn plugin) {
        this.plugin = plugin;
    }

    // When a player joins the server, makes sure they have a valid saved spawn, and moves them to it when they have to be moved
    // B12: rewritten as the join decision table of plan Task 16 (decisions D3, D7 and D11, and the join rows of R1). This runs on the async login thread, so it only touches thread-safe state and never a world API: spawnMap, the border snapshot, movedIds, requestSpawn (queues work for the re-roll worker), assignSpawn (blocks on the pool, which is correct on this thread and never on the main thread) and the event itself.
    // B12: a "valid" entry exists and lies inside the current border (not stale). A new player is always moved. A returning player is moved only when their logout position (the event's default location for them, a real-server check) is in the overworld and outside the border, tested with the exact double test (the one that also decides a rescue). A location in another world is never outside.
    // B12: a returning player who does not have to move NEVER waits. That is what keeps the first restart after installing the plugin on an established server from stalling every login for takeWaitMs: their missing or stale row is created by the re-roll worker after login. Join does not check the bypass permission (see the exemption scope of R4).
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {

        // B4: the profile id can be null. A ConcurrentHashMap rejects a null key and a row with a null uuid could never be matched to a player, so nothing is searched, saved or marked for such a player and the event's default location is left alone.
        final UUID joinId = event.getConnection().getProfile().getId();
        if (joinId == null)
            return;

        // B4: forget any mark an earlier, aborted join left for this UUID (the player disconnected before the join event, or this event fires a second time on reconfiguration). A mark is only put back below, when a spawn is applied now, so a stale one can never produce a message later.
        movedIds.remove(joinId);

        // B12: where the server would put the player, and whether this player has to be moved right now.
        final Location where = event.getSpawnLocation();
        final boolean isNew = event.isNewPlayer();
        final boolean outsideNow = !isNew && where.getWorld() == serverWorld && borderGuard.snap().outside(where.getX(), where.getZ());

        // B4: lock-free fast path. A returning player who already has an entry must never wait on the registration lock, which another player's slow step may be holding.
        RSS_DatabaseManager.PlayerData entry = spawnMap.get(joinId);
        final boolean valid = entry != null && !borderGuard.isStale(entry);

        // B12: a returning player who stays where they logged out is not moved and does not wait. A missing or stale row is created by the worker after login (D3), so the player keeps their position and still gets a spawn for their next bedless respawn.
        if (!isNew && !outsideNow) {
            if (!valid)
                borderGuard.requestSpawn(joinId);
            return;
        }

        // B12: this player must be moved now. Without a valid entry one is taken from the pool and registered (D3). This is the only place a login may wait, for at most takeWaitMs.
        if (!valid) {
            entry = functions.assignSpawn(joinId, takeWaitMs);

            // B12: no spawn in time. Nothing was saved and the next join tries again (D3). The player is placed by the fallback order of D11 (the world spawn when it is inside the border, the surface at the world origin only when it is not) when their default location is outside the border, and is otherwise left where the server put them. borderFallback reads only the published snapshots, so it touches no world API.
            if (entry == null) {
                final RSS_SpawnFunctions.Landing landing = functions.borderFallback(where);
                if (landing != null) {
                    event.setSpawnLocation(landing.where());

                    // The join event sends the BORDER text (decision D7, the "join fallback" case).
                    movedIds.put(joinId, MoveKind.BORDER);
                    plugin.getLogger().warning("RandomServerSpawn could not give player " + joinId + " a random spawn, and their location is outside the world border, so they were placed at " + landingName(landing) + " for this session. Nothing was saved, and their next join tries a random spawn again.");
                }
                return;
            }
        }

        // B2: placed through toLocation() so a saved spawn is the same block centre as every respawn. B12: a valid spawn is inside the border by definition, so it needs no fallback.
        event.setSpawnLocation(functions.toLocation(entry));

        // B4: remember that this player was moved, so the join event can tell them. Put after setSpawnLocation, so a mark exists only when a spawn was really applied.
        movedIds.put(joinId, MoveKind.SPAWN);
    }

    // Tells the player once, when they join, that a random spawn was applied to them
    // B4: the message is no longer gated on !hasPlayedBefore(). It goes out exactly when the spawn event applied a spawn (movedIds.remove returns the mark once), so it is sent once even if the spawn event fired twice, and never to a player who was not moved. B12 will also move returning players, who have played before. The text comes from msgSpawn, which also fixes the typo "Your have been spawned" (bug #22).
    @EventHandler
    public void onPlayerFirstJoin(PlayerJoinEvent event) {
        final MoveKind kind = movedIds.remove(event.getPlayer().getUniqueId());

        // B4: BORDER is not produced until B12, which adds its own branch and text here.
        // S4: border fix. The join fallback produces BORDER now, so the branch and its text (RSS_SpawnFunctions.msgBorder, the D7 text) are here. B12 reuses both.
        if (kind == MoveKind.SPAWN)
            event.getPlayer().sendMessage(RSS_SpawnFunctions.msgSpawn);
        else if (kind == MoveKind.BORDER)
            event.getPlayer().sendMessage(RSS_SpawnFunctions.msgBorder);
    }

    // Clears a leftover mark when a player leaves
    // B4: new. A player can disconnect between the spawn event and the join event. Clearing the mark here keeps the map from holding it, and the next spawn event for that UUID would clear it anyway.
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        movedIds.remove(event.getPlayer().getUniqueId());
    }

    // Respawns the player at their own saved spawn when they have no usable bed or respawn anchor, and keeps every respawn inside the world border
    // B12: rewritten as the respawn rules of plan Task 16 (R3 and D11). Main thread. B4 (the respawning player is looked up by UUID, bug #1), B11 (safeRespawn revalidates the saved spot, bug #19) and S4 (the border fallback) are all kept.
    // B12: R3. A respawn in another world is left alone. A bed or anchor respawn inside the border is left alone. A bed or anchor respawn OUTSIDE the border is treated as if there were no bed, so a shrunk or moved border can never trap a player in a death loop at their bed. This applies to every player, including holders of the bypass permission (the bypass only exempts the rescue, see RSS_BorderGuard.isExempt).
    // B12: no message is sent on respawn (decision D7).
    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        final Location spot = event.getRespawnLocation();
        if (spot.getWorld() != serverWorld)
            return;
        if ((event.isBedSpawn() || event.isAnchorSpawn()) && !borderGuard.snap().outside(spot.getX(), spot.getZ()))
            return;

        final UUID id = event.getPlayer().getUniqueId();
        final RSS_DatabaseManager.PlayerData ownSpawn = spawnMap.get(id);

        // B11: a valid saved spawn is revalidated, so a spot that was built over, flooded or set on fire never puts the player inside the obstruction. B12: a valid entry is inside the border, and safeRespawn keeps its column, so no border check is needed after it.
        if (ownSpawn != null && !borderGuard.isStale(ownSpawn)) {
            event.setRespawnLocation(functions.safeRespawn(ownSpawn));
            return;
        }

        // B12: a stale entry (outside the border) takes a ready spawn from the pool, which becomes their new saved spawn. poll never waits, so the main thread never blocks here. A missing entry is treated the same way (ruling: the plan names only stale entries, but D3 says every player without a row gets one, and a missing row at a bedless respawn means the join could not give one).
        final RSS_SpawnFunctions.SpawnPos cand = spawnPool.poll();
        if (cand != null) {
            final RSS_DatabaseManager.PlayerData fresh = functions.tryRegister(id, cand);
            if (fresh != null && !borderGuard.isStale(fresh)) {
                // Another thread registered this player first, so the candidate was not used and goes back to the pool.
                if (fresh.x() != cand.x() || fresh.y() != cand.y() || fresh.z() != cand.z())
                    spawnPool.giveBack(cand);
                event.setRespawnLocation(functions.toLocation(fresh));
                return;
            }
        }

        // S4: nothing usable is ready, so the player is placed by the fallback order of D11: the world spawn when it is inside the border (the default respawn location already is the world spawn for a bedless player), the surface at the world origin only when it is not, otherwise the default. Nothing is saved, and the entry is kept so the re-roll worker can still replace it.
        final RSS_SpawnFunctions.Landing landing = functions.borderFallback(event.getRespawnLocation());
        if (landing != null) {
            event.setRespawnLocation(landing.where());
            plugin.getLogger().warning("Respawn location of player " + event.getPlayer().getUniqueId() + " was outside the world border, so they respawned at " + landingName(landing) + " instead. Nothing was saved.");
        }
    }

    // The words a log line uses for the step of the fallback order that placed a player
    // S4: border fix 2. One place for the two phrases, so the join, new-player and respawn warnings agree and an admin can tell from the log which step was used.
    private static String landingName(RSS_SpawnFunctions.Landing landing) {
        return landing.atOrigin() ? "the surface at the world origin" : "the world spawn";
    }

    // B4: onPlayerLeaveEnd (PlayerChangedWorldEvent) is deleted (bug #21). It compared the player's respawn location to a freshly built Location with ==, which is never true, so it never did anything, and it was null for a bedless player anyway. Leaving The End already raises PlayerRespawnEvent (reason END_PORTAL), which onPlayerRespawn above handles.

    // Says whether a block lies inside the protected zone of any saved spawn
    // B9: new private helper (bug #22, the copy-pasted cube test). Every handler below that looks at a block passes the same four values (the block's world and its three coordinates) to the same check, so the call is written once here and the handlers stay short. The check itself is RSS_SpawnFunctions.isProtected.
    private static boolean blockInZone(Block block) {
        return functions.isProtected(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    // Says whether ANY of the given blocks lies inside a protected zone
    // B9: new private helper for the two piston handlers, which cancel the whole event as soon as one moved block is inside a zone. It stops at the first hit.
    private static boolean anyBlockInZone(List<Block> blocks) {
        for (Block movedBlock : blocks) {
            if (blockInZone(movedBlock))
                return true;
        }
        return false;
    }

    // Says whether a planned block (a BlockState that is not placed yet) lies inside the protected zone of any saved spawn
    // B10: new private helper (bug #15). A growing tree reports the blocks it WILL place as BlockStates, not as Blocks, so the Block helper above cannot take them. A state knows its world and coordinates, which is all isProtected needs.
    private static boolean stateInZone(BlockState state) {
        return functions.isProtected(state.getWorld(), state.getX(), state.getY(), state.getZ());
    }

    // Reads which way a piston block faces, or returns null when its block data says nothing about a direction
    // B10: new private helper (bug #15). Bukkit's BlockPistonRetractEvent#getDirection is not reliable: reports on the Spigot and Paper trackers say a sticky piston returns the way the blocks MOVE while a normal piston returns the way the piston FACES, and Paper may change it, so the same event can mean opposite things. The piston block's own facing never changes between those versions, so the movement direction is derived from it instead.
    // B10: null is not expected for a real piston (its data is Directional), it only keeps the callers from throwing if that ever changes. They fall back to the event's own direction.
    private static BlockFace pistonFacing(Block piston) {
        return piston.getBlockData() instanceof Directional facing ? facing.getFacing() : null;
    }

    // Says whether a piston event would put anything into a protected zone: a block it moves, or the piston head itself
    // B10: new private helper (bug #15). Before this the piston handlers only asked whether a moved block is INSIDE a zone right now, so a piston outside could push a block into a zone, and a piston outside could pull a block from outside to a cell inside, both unchecked. A moved block ends one cell further along the way it travels, and that destination cell is what is checked here, together with the old current-position check (rule one).
    // B10: extending moves everything the way the piston faces. Retracting (a sticky piston pulling a block) moves it the opposite way, toward the piston.
    // B10: ruling (the plan does not cover it). An extending piston with nothing to push still puts its head into the cell in front of it, which would destroy a flower or other soft block inside a zone. When nothing is moved (the list is empty) that front cell is checked as well. When something is moved the front cell is already one of the moved blocks, which rule one covers, so it is not checked twice.
    // B10: ruling (the plan does not cover it). The plan says the retract destination is the opposite face of getDirection(), which is wrong for the sticky convention above, so the facing is read from the piston block. When even that is unreadable, a retract checks BOTH neighbours of each moved block along the event's axis. That over-blocks a pulled block that sits next to a zone, and is accepted because it only runs for a block that is not directional, which a piston always is.
    private static boolean pistonEntersZone(BlockPistonEvent event, List<Block> moved, boolean extending) {
        // Rule one (Task 13, unchanged): a moved block inside a zone right now cancels the whole event.
        if (anyBlockInZone(moved))
            return true;

        final Block piston = event.getBlock();
        final BlockFace facing = pistonFacing(piston);

        if (extending) {
            // The blocks and the head all travel the way the piston faces. getDirection() is the head direction for extend on every version, so it is only the fallback here.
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

        // The facing could not be read, so check both neighbours along the event's axis, because either one can be the destination.
        final BlockFace along = event.getDirection();
        for (Block block : moved) {
            if (blockInZone(block.getRelative(along)) || blockInZone(block.getRelative(along.getOppositeFace())))
                return true;
        }
        return false;
    }

    // If a block is destroyed by a player in the protected spawn, cancel it
    // B9: rewritten (bugs #17 and #18, bug #22 copy-paste, decision D5). The copied loop, which built two Location objects for every saved spawn on every break, is replaced by one isProtected call. The zone size now follows the protection.radius setting instead of a hard-coded 16 (the effective half-width is still one less than the setting, 15 by default, exactly as before).
    // B9: ignoreCancelled = true. Without it this handler still ran for a break another plugin had already cancelled, told the player "You cannot destroy blocks here" for a break that was refused for another reason, and looped over every saved spawn for nothing. Bukkit skips the handler for such an event now.
    // B9: bypass (bug #17). A player who holds the bypass permission is let through. The zone applied to everybody, so nobody could place a bed, dig down or chop a tree near their own spawn, not even an admin. Operators hold randomserverspawn.bypass by default (plugin.yml), and the permission name is the protection.bypassPermission setting. Only block break and block place take the bypass: explosions, pistons and entities have no player to ask.
    // B10: the bypass now also covers a player's bucket use and a player's ignition (see the handlers at the end of this class). Explosions, pistons, fluids, growth, dispensers and fire with no player behind it still have no one to ask, so they are always stopped.
    // B9: the zone test runs first and the permission is read only when the block really is inside a zone. Nearly every block break on a server is far from any spawn, so this keeps a permission lookup off the common path. The result is the same as checking the permission first.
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
    // B9: rewritten, same change as the break handler above: one isProtected call instead of the copied loop, ignoreCancelled = true so an already cancelled placement gets no message, protection.radius instead of 16, and the bypass permission for players who hold it (bug #17).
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
    // B9: rewritten, one isProtected call instead of the copied loop, ignoreCancelled = true, protection.radius instead of 16. There is no bypass here: the changing entity is not necessarily a player, and the event has no player to ask.
    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (blockInZone(event.getBlock()))
            event.setCancelled(true);
    }

    // If a block is destroyed by an explosion in the protected spawn, cancel it
    // B9: rewritten, the protected blocks are removed from the explosion's block list with one isProtected call per block instead of a copied loop. A block of any other world is never removed and costs one reference compare, so an explosion in the Nether or the End no longer loops over every saved spawn for each of its blocks (bug #18). ignoreCancelled = true skips an explosion another plugin already cancelled, which has nothing left to filter.
    @EventHandler(ignoreCancelled = true)
    public void onExplosionChangeBlock(EntityExplodeEvent event) {
        event.blockList().removeIf(RSS_SpawnControlListeners::blockInZone);
    }

    // If a block is moved by a piston in the protected spawn, cancel it
    // B9: rewritten, anyBlockInZone replaces the copied nested loops (the cancel is the same: any moved block inside a zone cancels the whole event), ignoreCancelled = true, protection.radius instead of 16.
    // B10: now also checks where the moved blocks END UP, and the piston head when nothing is pushed (bug #15), through pistonEntersZone above. The current-position check of B9 is its first rule, so everything B9 cancelled is still cancelled.
    @EventHandler(ignoreCancelled = true)
    public void onPistonPush(BlockPistonExtendEvent event) {
        if (pistonEntersZone(event, event.getBlocks(), true))
            event.setCancelled(true);
    }

    // If a block is moved by a piston in the protected spawn, cancel it
    // B9: rewritten, same as onPistonPush above.
    // B10: same change as onPistonPush, for retracting pistons: a sticky piston pulling a block to a cell inside a zone is cancelled.
    @EventHandler(ignoreCancelled = true)
    public void onPistonPull(BlockPistonRetractEvent event) {
        if (pistonEntersZone(event, event.getBlocks(), false))
            event.setCancelled(true);
    }

    // If a player empties a bucket in the protected spawn, cancel it
    // B10: new (bug #15, bucket place). Pouring water or lava changed blocks in a zone with no handler watching. PlayerBucketEvent#getBlock is the block the liquid goes into.
    // B10: ruling (the plan gives no text). The message follows the style of the break and place messages. Plan note: confirm on a real server that getBlock is the target cell.
    // B10: ignoreCancelled = true and the bypass permission work exactly like the break and place handlers. The zone test runs first so most buckets never read the permission.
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
    // B10: new (bug #15, bucket pick-up). Scooping up a liquid removes it, which is a change to the zone. getBlock is the block being scooped. Same bypass rule and message style as above.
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
    // B10: new (bug #15, fluid flow). It cancels only when the flow ENTERS a zone: the destination is inside one and the source is outside every zone. Checking the destination alone would also freeze water and lava that is already flowing inside a zone, and the plan says natural flow must keep working there.
    // B10: the destination is tested first and the source only when the destination is inside a zone, so the common event (a flow nowhere near a spawn) costs one scan of the saved spawns, not two. This is the most frequent event the plugin listens to (plan performance note, decision D5).
    // B10: BlockFromToEvent also covers a dragon egg teleporting, which is a block moving into the zone as well, so cancelling it is right.
    @EventHandler(ignoreCancelled = true)
    public void onFluidFlow(BlockFromToEvent event) {
        if (!blockInZone(event.getToBlock()))
            return;

        if (blockInZone(event.getBlock()))
            return;

        event.setCancelled(true);
    }

    // If a block-sourced explosion (a respawn anchor, a bed in the Nether or the End) would destroy blocks in the protected spawn, keep those blocks
    // B10: new (bug #15, block-sourced explosions). The Task 13 handler only knows EntityExplodeEvent, which is TNT, creepers and the like. A respawn anchor exploding in the overworld raises BlockExplodeEvent instead. Same rule as the entity handler: the protected blocks are removed from the explosion's list, the explosion itself still happens.
    @EventHandler(ignoreCancelled = true)
    public void onBlockExplosion(BlockExplodeEvent event) {
        event.blockList().removeIf(RSS_SpawnControlListeners::blockInZone);
    }

    // If a growing tree or mushroom would place blocks in the protected spawn, drop those blocks from the growth
    // B10: new (bug #15, tree growth). A sapling next to a zone could grow leaves and logs into it. The planned blocks are filtered like an explosion's block list, so the part of the tree outside the zone still grows and the part inside does not (the plan says to filter, not to cancel).
    // B10: getBlocks returns BlockStates, so stateInZone is used.
    @EventHandler(ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        event.getBlocks().removeIf(RSS_SpawnControlListeners::stateInZone);
    }

    // If a dispenser or dropper would act on a cell in the protected spawn, cancel it
    // B10: new (bug #15, dispensers). A dispenser outside a zone can empty a water bucket, place fire or use bone meal on the cell it faces, and that cell is the target the plan asks to check. The dispenser's own cell does not matter: one inside a zone facing out is not cancelled.
    // B10: this cancels everything the dispenser would do into the zone, including harmless items such as an arrow. The event does not say which item, and picking items apart would be a guess for the owner to review. It is a limit to know about, not a bug.
    // B10: a block whose data has no facing is left alone. A real dispenser or dropper always has one, so this cannot be reached in practice, and cancelling would be a guess.
    @EventHandler(ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent event) {
        final Block dispenser = event.getBlock();

        if (!(dispenser.getBlockData() instanceof Directional facing))
            return;

        if (blockInZone(dispenser.getRelative(facing.getFacing())))
            event.setCancelled(true);
    }

    // If a block in the protected spawn would burn down, cancel it
    // B10: new (decision D9, bug #15). Fire already burning outside a zone, or lit by a bypass holder inside it, could still destroy wood in the zone. The burning block is the one that is checked.
    @EventHandler(ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        if (blockInZone(event.getBlock()))
            event.setCancelled(true);
    }

    // If fire would be lit in the protected spawn, cancel it
    // B10: new (decision D9). Fire with no player behind it (lava, lightning, a spreading fire) is always cancelled inside a zone, whatever permissions anyone online holds. A player's ignition (flint and steel, a fire charge) is cancelled with a message in the style of the break and place messages, unless that player holds the bypass permission.
    // B10: side effect noted in the plan: a player without the permission cannot light a campfire or a portal inside a zone, if those raise this event (confirm on a real server which of them do).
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
}
