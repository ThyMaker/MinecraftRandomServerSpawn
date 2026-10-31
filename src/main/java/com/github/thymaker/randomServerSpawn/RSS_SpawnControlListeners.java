package com.github.thymaker.randomServerSpawn;

// B4: imports changed with the code. Bukkit (the scheduler call moved into RSS_SpawnFunctions.assignSpawn), World and PlayerChangedWorldEvent (only the deleted onPlayerLeaveEnd used them) are removed. PlayerQuitEvent (the new quit handler) and ConcurrentHashMap (movedIds) are added.
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;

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

    // When a player joins the server, makes sure they have a saved spawn, and moves them to it if they are joining for the first time
    // B4: rewritten (bugs #2 and #20, decisions D3 and D7). This runs on the async login thread, so it only touches thread-safe state: spawnMap, movedIds, assignSpawn (one lock) and the event itself.
    @EventHandler
    public void onPlayerJoin(AsyncPlayerSpawnLocationEvent event) {

        // B4: the profile id can be null. A ConcurrentHashMap rejects a null key and a row with a null uuid could never be matched to a player, so nothing is searched, saved or marked for such a player and the event's default location is left alone.
        final UUID joinId = event.getConnection().getProfile().getId();
        if (joinId == null)
            return;

        // B4: forget any mark an earlier, aborted join left for this UUID (the player disconnected before the join event, or this event fires a second time on reconfiguration). A mark is only put back below, when a spawn is applied now, so a stale one can never produce a message later.
        movedIds.remove(joinId);

        // B4: lock-free fast path. A returning player who already has an entry must never wait on the registration lock, which another player's slow search may be holding.
        RSS_DatabaseManager.PlayerData entry = spawnMap.get(joinId);

        // B4: no entry yet (D3): find one, register it in memory and queue the row. assignSpawn re-checks under its lock, so two events for one UUID, or two different new players, give exactly one registration each.
        if (entry == null)
            entry = functions.assignSpawn(joinId, takeWaitMs);

        // S4: ruling, a file the plan's Task 11 file list does not name. assignSpawn now takes the longest wait in milliseconds (the spawn.takeWaitMs setting) because it waits for a ready spawn from the pool instead of searching. Task 16 (B12) uses the same call in its join table, so this is the call site's final form. This handler runs on the async login thread, which is exactly where the blocking wait belongs (never on the main thread).
        // B4: assignSpawn returns null from B6 on, when no safe spot was found. Nothing was saved then, so leave the default location alone and the next join tries again.
        // S4: it also returns null now when the pool had no spawn ready within takeWaitMs.
        // S4: border fix (death loop after a border shrink). No random spawn means the player keeps the default location: the world spawn for a new player, their logout position for a returning one. If that spot is outside the world border, border damage kills them and they come straight back, so they are placed somewhere inside it instead, for this session only. Nothing is saved, and the next join tries for a random spawn again. A default location that is inside the border, or in another world, is left alone as before.
        // S4: border fix 2 (the three-step order). Where they are placed is decided by borderFallback: the world spawn when the world spawn is inside the border, and the surface at the world origin ONLY when the world spawn is outside the border too. The first version always used the origin, which also fired when the default spot was outside the border while the world spawn itself was inside (for example a returning player's logout position, or a new player the server placed a few blocks off the world spawn: vanilla spreads new players by the spawnRadius game rule, which is a real-server check for this plugin).
        // S4: this runs on the async login thread. borderFallback reads only the published snapshots and the event's own location, so it touches no world API.
        if (entry == null) {
            final RSS_SpawnFunctions.Landing landing = functions.borderFallback(event.getSpawnLocation());
            if (landing != null) {
                event.setSpawnLocation(landing.where());

                // The join event sends the BORDER text (decision D7, the "join fallback" case).
                movedIds.put(joinId, MoveKind.BORDER);
                plugin.getLogger().warning("RandomServerSpawn could not give player " + joinId + " a random spawn, and their default location is outside the world border, so they were placed at " + landingName(landing) + " for this session. Nothing was saved, and their next join tries a random spawn again.");
            }
            return;
        }

        // B4: only a new player is moved to the spawn (bug #2: the old code moved a returning player who simply had no row, away from their logout position). A returning player keeps their location and the entry just becomes their respawn point when they have no bed. B12 adds the rule for logout positions outside the world border.
        if (event.isNewPlayer()) {
            // B2: placed through toLocation() so a saved spawn is the same block centre as every respawn.
            final Location saved = functions.toLocation(entry);

            // S4: border fix 2 (the three-step order). A saved random spawn that is inside the border is used as it is. One that is outside the border (the border shrank or moved since it was saved, and this player has a row but is joining as a new player) is replaced by the world spawn when that is inside the border, and by the world origin only when it is not. When neither exists the saved spawn is still used, exactly as before this change, because nothing better is available.
            // S4: the row is never changed here (Task 16 re-rolls stale rows of online owners), and nothing is saved.
            final RSS_SpawnFunctions.Landing landing = functions.borderFallback(saved);
            if (landing != null) {
                event.setSpawnLocation(landing.where());
                movedIds.put(joinId, MoveKind.BORDER);
                plugin.getLogger().warning("The saved spawn of new player " + joinId + " is outside the world border, so they were placed at " + landingName(landing) + " for this session instead. Their saved row was not changed.");
                return;
            }
            event.setSpawnLocation(saved);

            // B4: remember that this player was moved, so the join event can tell them. Put after setSpawnLocation, so a mark exists only when a spawn was really applied.
            movedIds.put(joinId, MoveKind.SPAWN);
        }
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

    // Respawns the player at their own saved spawn if they do not have a valid bed or respawn anchor
    // B4: looks the respawning player up by UUID (bug #1). The old loop took the first entry in the collection with no UUID comparison, so everybody respawned at the same stranger's spawn. A player with no entry is left alone, so they get the vanilla respawn.
    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        if (!event.isBedSpawn() && !event.isAnchorSpawn()) {
            final RSS_DatabaseManager.PlayerData ownSpawn = spawnMap.get(event.getPlayer().getUniqueId());
            if (ownSpawn != null)
                event.setRespawnLocation(functions.toLocation(ownSpawn));

            // S4: border fix (death loop after a border shrink). The spot chosen above is the player's saved spawn, or the vanilla respawn at the world spawn when they have none. After a shrink either can be outside the border, so a player would respawn, take border damage, die, and respawn at the same place forever. When the spot is outside the border they respawn somewhere inside it instead.
            // S4: border fix 2 (the three-step order). A saved spawn inside the border is kept (the line above). A spot outside the border becomes the world spawn when that is inside the border, and the surface at the world origin only when the world spawn is outside it too. The first version always used the origin.
            // S4: temporary by design: nothing is saved and the player's row is kept as it is, so Task 16 (B12) can still re-roll a stale spawn. No message is sent on respawn (decision D7). Bed and anchor respawns are not touched here, they are Task 16's rule R3. Main thread, so the snapshot reads are all there is to it.
            final RSS_SpawnFunctions.Landing landing = functions.borderFallback(event.getRespawnLocation());
            if (landing != null) {
                event.setRespawnLocation(landing.where());
                plugin.getLogger().warning("Respawn location of player " + event.getPlayer().getUniqueId() + " was outside the world border, so they respawned at " + landingName(landing) + " instead. Nothing was saved.");
            }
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

    // If a block is destroyed by a player in the protected spawn, cancel it
    // B9: rewritten (bugs #17 and #18, bug #22 copy-paste, decision D5). The copied loop, which built two Location objects for every saved spawn on every break, is replaced by one isProtected call. The zone size now follows the protection.radius setting instead of a hard-coded 16 (the effective half-width is still one less than the setting, 15 by default, exactly as before).
    // B9: ignoreCancelled = true. Without it this handler still ran for a break another plugin had already cancelled, told the player "You cannot destroy blocks here" for a break that was refused for another reason, and looped over every saved spawn for nothing. Bukkit skips the handler for such an event now.
    // B9: bypass (bug #17). A player who holds the bypass permission is let through. The zone applied to everybody, so nobody could place a bed, dig down or chop a tree near their own spawn, not even an admin. Operators hold randomserverspawn.bypass by default (plugin.yml), and the permission name is the protection.bypassPermission setting. Only block break and block place take the bypass: explosions, pistons and entities have no player to ask.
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
    // B9: rewritten, anyBlockInZone replaces the copied nested loops (the cancel is the same: any moved block inside a zone cancels the whole event), ignoreCancelled = true, protection.radius instead of 16. It still checks only where the moved blocks are now. B10 (Task 14) adds the check on where they are pushed to.
    @EventHandler(ignoreCancelled = true)
    public void onPistonPush(BlockPistonExtendEvent event) {
        if (anyBlockInZone(event.getBlocks()))
            event.setCancelled(true);
    }

    // If a block is moved by a piston in the protected spawn, cancel it
    // B9: rewritten, same as onPistonPush above.
    @EventHandler(ignoreCancelled = true)
    public void onPistonPull(BlockPistonRetractEvent event) {
        if (anyBlockInZone(event.getBlocks()))
            event.setCancelled(true);
    }
}
