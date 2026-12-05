package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.entity.EntityBreakByEntityEvent;
import io.papermc.paper.event.entity.EntityBreakEvent;
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Cushion;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Painting;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnControlListeners implements Listener {

    private final RandomServerSpawn plugin;
    // Players whose spawn location was set at the spawn event and who have not joined yet
    private final ConcurrentHashMap<UUID, MoveKind> movedIds = new ConcurrentHashMap<>();

    public RSS_SpawnControlListeners(RandomServerSpawn plugin) {
        this.plugin = plugin;
    }

    // The words a log line uses for the step of the fallback order that placed a player
    private static String landingName(RSS_SpawnFunctions.Landing landing) {
        return landing.atOrigin() ? "the surface at the world origin" : "the world spawn";
    }

    // The words a log line uses for the landing a Stand result put a player at
    private static String standName(RSS_SpawnFunctions.Stand stand) {
        return stand.step() == RSS_SpawnFunctions.StandStep.ORIGIN ? "the surface at the world origin" : "the world spawn";
    }

    // Says whether a block lies inside the protected zone of any saved spawn
    private static boolean blockInZone(Block block) {
        return functions.isProtected(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    // Says whether a block is inside a protected zone, or is one half of a two-block structure whose other half is inside one
    private static boolean inZoneOrTwin(Block block) {
        if (blockInZone(block))
            return true;

        final Block twin = otherHalf(block);
        return twin != null && blockInZone(twin);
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

    // Says whether ANY of the given planned blocks lies inside a protected zone
    private static boolean anyStateInZone(List<BlockState> states) {
        for (BlockState state : states) {
            if (stateInZone(state))
                return true;
        }
        return false;
    }

    // Whether an entity stands in the protected zone of any saved spawn, judged by the block cell of its position.
    private static boolean entityInZone(Entity entity) {
        final Location at = entity.getLocation();
        return functions.isProtected(at.getWorld(), at.getBlockX(), at.getBlockY(), at.getBlockZ());
    }

    // Whether an entity is one of the four kinds this plugin protects: an armor stand, an item frame (a glow item frame is an ItemFrame too), a painting or a cushion
    private static boolean isGuardedEntity(Entity entity) {
        return entity instanceof ArmorStand || entity instanceof ItemFrame || entity instanceof Painting || entity instanceof Cushion;
    }

    // Finds the player behind a cause of damage or removal, or returns null when there is none.
    private static Player playerBehind(Entity cause) {
        if (cause instanceof Player player)
            return player;
        if (cause instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter)
            return shooter;
        return null;
    }

    // The least number of ticks between two refusal messages to the same player
    private static final int denyGapTicks = 40;

    // The tick each player was last sent a refusal message, so holding a mouse button on a protected block does not flood their chat
    private static final ConcurrentHashMap<UUID, Integer> lastDeny = new ConcurrentHashMap<>();

    // Tells a player why something was refused, at most once per denyGapTicks
    private static void deny(Player player, String text) {
        if (player == null)
            return;

        final int now = Bukkit.getCurrentTick();
        final Integer last = lastDeny.get(player.getUniqueId());
        if (last != null && now - last < denyGapTicks)
            return;

        lastDeny.put(player.getUniqueId(), now);
        player.sendMessage(text);
    }

    // Finds the other half of a two-block structure (a bed, a door, a tall plant), or returns null for every other block. Breaking one half makes the game remove the other half too.
    private static Block otherHalf(Block block) {
        final BlockData data = block.getBlockData();
        final Block other;

        if (data instanceof Bed bed)
            other = block.getRelative(bed.getPart() == Bed.Part.FOOT ? bed.getFacing() : bed.getFacing().getOppositeFace());
        else if (data instanceof Bisected tall && !(data instanceof Stairs) && !(data instanceof TrapDoor))
            other = block.getRelative(tall.getHalf() == Bisected.Half.BOTTOM ? BlockFace.UP : BlockFace.DOWN);
        else
            return null;

        // Only a block of the same type counts as the other half
        return other.getType() == block.getType() ? other : null;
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
                return inZoneOrTwin(piston.getRelative(push));

            for (Block block : moved) {
                if (inZoneOrTwin(block.getRelative(push)))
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
            // tryAssign logs nothing when it finds no spawn, so this handler reports a failed search
            entry = functions.tryAssign(joinId, takeWaitMs);

            if (entry == null) {
                final RSS_SpawnFunctions.Landing landing = functions.borderFallback(where);
                if (landing != null) {
                    event.setSpawnLocation(landing.where());

                    // The join event sends the BORDER text
                    movedIds.put(joinId, MoveKind.BORDER);
                }

                // One warning for every failed search
                plugin.getLogger().warning("RandomServerSpawn could not give player " + joinId + " a random spawn within " + takeWaitMs + " ms because the spawn pool had no free safe spot ready, so nothing was saved. " + (landing != null ? "Their location is outside the world border, so they were placed at " + landingName(landing) + " for this session. " : "They keep the location the server chose for them for this session. ") + "Their next join will try a random spawn again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
                return;
            }
        }

        event.setSpawnLocation(functions.toLocation(entry));

        movedIds.put(joinId, MoveKind.SPAWN);
    }

    // Tells the player once, when they join, that a random spawn was applied to them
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

        // Border check for every join, queued after the settle step above so the two never race
        try {
            Bukkit.getScheduler().runTask(plugin, () -> borderGuard.rescueJoined(player));
        } catch (RuntimeException e) {
            // The scheduler refuses new tasks when the plugin was disabled meanwhile, so there is nothing left to check
        }
    }

    // Looks at the saved spot the player was just put at, nudges them once to a safe spot if it is no longer safe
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
                // A landing is the world spawn or the world origin and not their spawn area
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

    // Teleports a joined player once to a corrected spot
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

    // Runs a task on the main thread: directly when already there, otherwise through the scheduler. A refusal (the plugin was disabled) drops the task, because nothing is left to do on a server that is stopping.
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

        // Forgets the refusal-message cooldown too, so the map never keeps an entry for a player who left
        lastDeny.remove(event.getPlayer().getUniqueId());
    }

    // Puts a respawning player where standSpot said, and logs when that is a fallback landing because no safe spot exists at or near their saved spawn.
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
        // Breaking one half of a bed, a door or a tall plant also removes the other half, so a half outside the zone is protected too when its other half is inside it.
        final Block broken = event.getBlock();
        if (!blockInZone(broken)) {
            final Block twin = otherHalf(broken);
            if (twin == null || !blockInZone(twin))
                return;
        }

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(event.getPlayer(), "You cannot destroy blocks here. This is a protected spawn!");
    }

    // If a block is placed by a player in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBlockPlacedInSpawn(BlockPlaceEvent event) {
        // A multi-block placement fires BlockMultiPlaceEvent, where getBlock() is only one of its cells. Every replaced cell is checked too, so a bed or door placed outside the zone cannot put its other half inside it.
        if (!blockInZone(event.getBlock()) && !(event instanceof BlockMultiPlaceEvent multi && anyStateInZone(multi.getReplacedBlockStates())))
            return;

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(event.getPlayer(), "You cannot place blocks here. This is a protected spawn!");
    }

    // If a block is changed by an entity in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (inZoneOrTwin(event.getBlock()))
            event.setCancelled(true);
    }

    // If a block is destroyed by an explosion in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onExplosionChangeBlock(EntityExplodeEvent event) {
        event.blockList().removeIf(RSS_SpawnControlListeners::inZoneOrTwin);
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
        deny(event.getPlayer(), "You cannot empty a bucket here. This is a protected spawn!");
    }

    // If a player fills a bucket in the protected spawn, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        if (event.getPlayer().hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(event.getPlayer(), "You cannot fill a bucket here. This is a protected spawn!");
    }

    // If a liquid flows into the protected spawn from outside, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onFluidFlow(BlockFromToEvent event) {
        if (!inZoneOrTwin(event.getToBlock()))
            return;

        if (blockInZone(event.getBlock()))
            return;

        event.setCancelled(true);
    }

    // If a block-sourced explosion (a respawn anchor, a bed in the Nether or the End) would destroy blocks in the protected spawn, keep those blocks
    @EventHandler(ignoreCancelled = true)
    public void onBlockExplosion(BlockExplodeEvent event) {
        event.blockList().removeIf(RSS_SpawnControlListeners::inZoneOrTwin);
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

        if (inZoneOrTwin(dispenser.getRelative(facing.getFacing())))
            event.setCancelled(true);
    }

    // If a block in the protected spawn would burn down, cancel it
    @EventHandler(ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        if (inZoneOrTwin(event.getBlock()))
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
            deny(igniter, "You cannot light fires here. This is a protected spawn!");
    }

    // If a block formed in a protected spawn, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent event) {
        if (blockInZone(event.getBlock()))
            event.setCancelled(true);
    }

    // If a block spreads into a protected spawn from outside it, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        if (blockInZone(event.getBlock()) && !blockInZone(event.getSource()))
            event.setCancelled(true);
    }

    // If a block in a protected spawn would fade, melt or disappear, cancel it, except fire.
    @EventHandler(ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) {
        if (!blockInZone(event.getBlock()))
            return;

        final Material type = event.getBlock().getType();
        if (type == Material.FIRE || type == Material.SOUL_FIRE)
            return;

        event.setCancelled(true);
    }

    // Says whether a player holds a water bottle and clicked a block that the bottle would turn into mud (dirt, coarse dirt or rooted dirt). A water bottle does nothing to any other block, so drinking next to the ground stays allowed.
    private static boolean isMudBottle(ItemStack held, Block clicked) {
        // The cheap item test comes first, because this runs for every item used on a block anywhere in the world
        if (held.getType() != Material.POTION)
            return false;

        final Material ground = clicked.getType();
        if (ground != Material.DIRT && ground != Material.COARSE_DIRT && ground != Material.ROOTED_DIRT)
            return false;

        return held.getItemMeta() instanceof PotionMeta bottle && bottle.getBasePotionType() == PotionType.WATER;
    }

    // If a player uses a hoe, a shovel, an axe or bone meal on a block in a protected spawn, or a water bottle on dirt there, deny the item.
    @EventHandler(ignoreCancelled = true)
    public void onSpawnItemUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK)
            return;

        final Block clicked = event.getClickedBlock();
        final ItemStack held = event.getItem();
        if (clicked == null || held == null)
            return;

        // The cheap item test comes before the zone loop, because this event fires for every click in the world
        final Material type = held.getType();
        if (type != Material.BONE_MEAL && !Tag.ITEMS_HOES.isTagged(type) && !Tag.ITEMS_SHOVELS.isTagged(type) && !Tag.ITEMS_AXES.isTagged(type) && !isMudBottle(held, clicked))
            return;

        if (!blockInZone(clicked))
            return;

        final Player user = event.getPlayer();
        if (user.hasPermission(bypassPerm))
            return;

        event.setUseItemInHand(Event.Result.DENY);
        deny(user, "You cannot use hoes, shovels, axes, bone meal or water bottles here. This is a protected spawn!");
    }

    // If bone meal would change a protected spawn, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onBlockFertilize(BlockFertilizeEvent event) {
        if (!blockInZone(event.getBlock()) && !anyStateInZone(event.getBlocks()))
            return;

        final Player fertilizer = event.getPlayer();
        if (fertilizer != null && fertilizer.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(fertilizer, "You cannot use bone meal here. This is a protected spawn!");
    }

    // If a sponge would absorb liquid from a protected spawn, keep that liquid.
    @EventHandler(ignoreCancelled = true)
    public void onSpongeAbsorb(SpongeAbsorbEvent event) {
        event.getBlocks().removeIf(RSS_SpawnControlListeners::stateInZone);
    }

    // If an armor stand or a cushion would be placed in a protected spawn, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onArmorStandPlace(EntityPlaceEvent event) {
        final Entity placed = event.getEntity();
        // Boats, minecarts and end crystals fire this event too and stay unprotected, but cushions (new in 26.3) are protected like armor stands
        if (!(placed instanceof ArmorStand) && !(placed instanceof Cushion))
            return;

        if (!entityInZone(placed) && !blockInZone(event.getBlock().getRelative(event.getBlockFace())))
            return;

        final Player placer = event.getPlayer();
        if (placer != null && placer.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        // The text names what was refused
        deny(placer, placed instanceof Cushion ? "You cannot place cushions here. This is a protected spawn!" : "You cannot place armor stands here. This is a protected spawn!");
    }

    // If a player changed an armor stand in a protected spawn, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onArmorStandEdit(PlayerArmorStandManipulateEvent event) {
        if (!entityInZone(event.getRightClicked()))
            return;

        final Player editor = event.getPlayer();
        if (editor.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(editor, "You cannot change armor stands here. This is a protected spawn!");
    }

    // If an armor stand, item frame, painting or cushion in a protected spawn would be damaged, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onGuardedDamage(EntityDamageEvent event) {
        final Entity target = event.getEntity();
        if (!isGuardedEntity(target))
            return;

        if (!entityInZone(target))
            return;

        final EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause == EntityDamageEvent.DamageCause.KILL || cause == EntityDamageEvent.DamageCause.VOID
                || cause == EntityDamageEvent.DamageCause.SUICIDE || cause == EntityDamageEvent.DamageCause.CUSTOM)
            return;

        final Player culprit = event instanceof EntityDamageByEntityEvent byEntity ? playerBehind(byEntity.getDamager()) : null;
        if (culprit != null && culprit.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(culprit, "You cannot destroy armor stands, item frames, paintings or cushions here. This is a protected spawn!");
    }

    // If an item frame or painting would be placed in a protected spawn, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onHangingPlace(HangingPlaceEvent event) {
        final Entity placed = event.getEntity();
        if (!isGuardedEntity(placed))
            return;

        if (!entityInZone(placed) && !blockInZone(event.getBlock().getRelative(event.getBlockFace())))
            return;

        final Player placer = event.getPlayer();
        if (placer != null && placer.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(placer, "You cannot place item frames or paintings here. This is a protected spawn!");
    }

    // If an item frame or painting in a protected spawn would be broken by an entity or an explosion, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onHangingBreak(HangingBreakEvent event) {
        final Entity hanging = event.getEntity();
        if (!isGuardedEntity(hanging))
            return;

        if (!entityInZone(hanging))
            return;

        final HangingBreakEvent.RemoveCause cause = event.getCause();
        if (cause != HangingBreakEvent.RemoveCause.ENTITY && cause != HangingBreakEvent.RemoveCause.EXPLOSION)
            return;

        final Player culprit = event instanceof HangingBreakByEntityEvent byEntity ? playerBehind(byEntity.getRemover()) : null;
        if (culprit != null && culprit.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(culprit, "You cannot destroy armor stands, item frames or paintings here. This is a protected spawn!");
    }

    // If a player placed an item in, took an item out of, or rotated an item frame in a protected spawn, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onFrameChange(PlayerItemFrameChangeEvent event) {
        if (!entityInZone(event.getItemFrame()))
            return;

        final Player changer = event.getPlayer();
        if (changer.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(changer, "You cannot change item frames here. This is a protected spawn!");
    }

    // If a cushion in a protected spawn would be broken by an entity or an explosion, cancel it.
    @EventHandler(ignoreCancelled = true)
    public void onCushionBreak(EntityBreakEvent event) {
        final Entity cushion = event.getEntity();
        // Every other entity that fires this event is left alone, and the cheap type test comes before the zone loop
        if (!(cushion instanceof Cushion))
            return;

        if (!entityInZone(cushion))
            return;

        // Physics (the block under it was removed), obstruction and uncategorised causes pass, like for item frames, because they follow block changes this plugin already controls
        final EntityBreakEvent.RemoveCause cause = event.getCause();
        if (cause != EntityBreakEvent.RemoveCause.ENTITY && cause != EntityBreakEvent.RemoveCause.EXPLOSION)
            return;

        // The player behind the break: the remover, or the shooter of a projectile. Null for mobs and explosions, which are cancelled with no message
        final Player culprit = event instanceof EntityBreakByEntityEvent byEntity ? playerBehind(byEntity.getRemover()) : null;
        if (culprit != null && culprit.hasPermission(bypassPerm))
            return;

        event.setCancelled(true);
        deny(culprit, "You cannot destroy cushions here. This is a protected spawn!");
    }

    // Which message a moved player gets when they join
    private enum MoveKind {SPAWN, BORDER}
}
