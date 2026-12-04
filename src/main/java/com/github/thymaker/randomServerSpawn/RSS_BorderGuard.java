package com.github.thymaker.randomServerSpawn;

import io.papermc.paper.event.world.border.WorldBorderBoundsChangeEvent;
import io.papermc.paper.event.world.border.WorldBorderBoundsChangeFinishEvent;
import io.papermc.paper.event.world.border.WorldBorderCenterChangeEvent;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.logging.Level;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

// Keeps an immutable snapshot of the world border and of the world spawn
public class RSS_BorderGuard implements Listener {

    // How often the snapshots are refreshed, in ticks
    private static final long refreshTicks = 100L;

    // The world origin column the temporary fallback lands on
    private static final double originX = 0.5;
    private static final double originZ = 0.5;

    private final RandomServerSpawn plugin;
    private final RSS_SpawnFunctions fn;

    // Players whose rescue teleport is in flight
    private final ConcurrentHashMap<UUID, Long> guarded = new ConcurrentHashMap<>();

    // Players with a re-roll request queued or running
    private final Set<UUID> queued = ConcurrentHashMap.newKeySet();

    // The single re-roll worker thread
    private final ExecutorService reroll = Executors.newSingleThreadExecutor(task -> {
        final Thread worker = new Thread(task, "RSS-reroll");
        worker.setDaemon(true);
        return worker;
    });

    // The pool to notify when a new snapshot is published
    private volatile RSS_SpawnPool pool;

    // The latest snapshots
    private volatile RSS_SpawnFunctions.BorderSnap snapNow;
    private volatile PointD spawnNow;

    // The repeating refresh task, kept so stop() can cancel it
    private BukkitTask refreshTask;

    // The latest landing on the surface at the world origin, as plain numbers
    private volatile PointD originNow;

    // True while the origin chunk is being loaded, so only one load is ever requested
    private boolean originLoading;

    // True after the "world origin and world spawn are both outside the border" warning was logged
    private boolean originWarned;

    // Set by stop()
    private volatile boolean stopped;

    // True while a gradual (timed) border move is in progress
    private boolean moving;

    // The live border as the last sweep sampled it during a gradual move
    private RSS_SpawnFunctions.BorderSnap lastSample;

    // How many players the last rescue pass could not move and how many online players the last sweep found without a valid spawn
    private int lastStuck;
    private int lastWaiting;

    public RSS_BorderGuard(RandomServerSpawn plugin, RSS_SpawnFunctions fn) {
        this.plugin = plugin;
        this.fn = fn;
    }

    // Centres a block coordinate on its block
    private static double centre(double v) {
        return Math.floor(v) + 0.5;
    }

    // Links the pool
    public void attach(RSS_SpawnPool pool) {
        this.pool = pool;
    }

    // Takes the first snapshots and starts the refresh timer
    public void start() {
        final RSS_SpawnFunctions.BorderSnap first = fn.liveBorder();
        snapNow = first;
        spawnNow = readSpawn();

        final RSS_SpawnFunctions.Bounds area = first.blocks();
        if (!area.isEmpty()) {
            final long width = (long) area.maxX() - area.minX() + 1;
            final long depth = (long) area.maxZ() - area.minZ() + 1;
            if (Math.max(width, depth) <= minGap)
                plugin.getLogger().warning("Setting spawn.minGap(" + minGap + ") is not smaller than the world border(" + Math.max(width, depth) + " blocks across), so no second random spawn can fit and only the first new player gets one. Later new players get the default spawn for their session. Make the border larger or lower spawn.minGap.");
        }

        refreshTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> refresh(), refreshTicks, refreshTicks);

        try {
            refreshOrigin();
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not read the world origin for its border fallback. The fallback is unavailable until the next refresh.", e);
        }
    }

    // Stops the refresh timer, the re-roll worker, and every damage shield
    public void stop() {
        stopped = true;
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }

        reroll.shutdownNow();
        try {
            if (!reroll.awaitTermination(2, TimeUnit.SECONDS))
                plugin.getLogger().warning("RandomServerSpawn's re-roll worker did not stop within 2 seconds. A spawn it was registering may be queued after the database flush, and would be lost on this shutdown.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        guarded.clear();
        queued.clear();
    }

    // The latest border snapshot
    public RSS_SpawnFunctions.BorderSnap snap() {
        return snapNow;
    }

    // The landing at the world spawn, or null when the world spawn is outside the world border
    public PointD spawnLanding() {
        final PointD spawn = spawnNow;
        if (spawn == null)
            return null;

        final double landX = centre(spawn.x());
        final double landZ = centre(spawn.z());
        return snapNow.outside(landX, landZ) ? null : new PointD(landX, spawn.y(), landZ);
    }

    // The temporary landing on the surface at the world origin
    public PointD originLanding() {
        final PointD landing = originNow;
        if (landing == null)
            return null;
        return snapNow.outside(landing.x(), landing.z()) ? null : landing;
    }

    // Publishes a new border snapshot and tells the pool
    public void publish(RSS_SpawnFunctions.BorderSnap s) {
        snapNow = s;
        final RSS_SpawnPool target = pool;
        if (target != null)
            target.onBoundsChanged();
    }

    // The safety net under the border events and the retry for everything the events could not finish
    private void refresh() {
        final RSS_SpawnFunctions.BorderSnap live = fn.liveBorder();

        if (moving) {
            if (live.equals(lastSample)) {
                moving = false;
                lastSample = null;
                applyBorder(live);
            } else {
                lastSample = live;
            }
            return;
        }

        if (!live.equals(snapNow))
            plugin.getLogger().info("RandomServerSpawn found the world border different from its last snapshot at the periodic check, so it refreshed the snapshot.");
        applyBorder(live);
    }

    // Makes a border snapshot the current one and acts on it
    private void applyBorder(RSS_SpawnFunctions.BorderSnap s) {
        spawnNow = readSpawn();
        publish(s);
        try {
            refreshOrigin();
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not refresh the world origin for its border fallback.", e);
        }
        rescuePass(s);
        queueStale(s);
    }

    // Measures the surface at the world origin, loading its chunk first only when there is nothing to go on
    private void refreshOrigin() {
        final RSS_SpawnFunctions.BorderSnap now = snapNow;
        final boolean originOut = now.outside(originX, originZ);
        final PointD spawn = spawnNow;

        final boolean spawnOut = now.outside(centre(spawn.x()), centre(spawn.z()));

        if (originOut && spawnOut) {
            if (!originWarned) {
                originWarned = true;
                plugin.getLogger().warning("The world border excludes both the world spawn and the world origin, so the plugin has no fallback landing. A player who cannot be given a random spawn will be placed at the default spawn outside the border, where border damage can kill them over and over. Move or enlarge the world border so it contains the world origin (0, 0).");
            }
        } else {
            originWarned = false;
        }

        if (originOut)
            return;

        if (serverWorld.isChunkLoaded(0, 0)) {
            originNow = readOrigin();
            return;
        }

        if (originNow != null || originLoading)
            return;

        originLoading = true;
        serverWorld.getChunkAtAsync(0, 0).whenComplete((chunk, err) -> onMain(() -> {
            originLoading = false;
            if (err == null)
                originNow = readOrigin();
        }));
    }

    // Reads the surface at the world origin and returns it as a landing
    private PointD readOrigin() {
        final int groundY = serverWorld.getHighestBlockYAt(0, 0, HeightMap.MOTION_BLOCKING);

        // An empty column reads as one block below the world
        if (groundY < serverWorld.getMinHeight())
            return null;
        return new PointD(originX, groundY + 1, originZ);
    }

    // Runs a task on the main thread: directly when already there, otherwise through the scheduler
    private void onMain(Runnable task) {
        if (stopped)
            return;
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

    // True when the player may ignore the border rescue
    public boolean isExempt(Player p) {
        return p.hasPermission(bypassPerm);
    }

    // True when a saved spawn lies outside the current border
    public boolean isStale(RSS_DatabaseManager.PlayerData d) {
        return !snapNow.blocks().contains(d.x(), d.z());
    }

    // Asks the worker to create the missing row, or replace the stale one, of a player
    public void requestSpawn(UUID id) {
        if (stopped || id == null)
            return;
        if (!queued.add(id))
            return;
        try {
            reroll.execute(() -> runReroll(id));
        } catch (RejectedExecutionException e) {
            // The worker was stopped
            queued.remove(id);
        }
    }

    // Asks for a new spawn for every online player whose saved spawn is missing or outside the snapshot
    public void queueStale(RSS_SpawnFunctions.BorderSnap s) {
        int waiting = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                final UUID id = p.getUniqueId();
                final RSS_DatabaseManager.PlayerData d = spawnMap.get(id);
                if (d == null || !s.blocks().contains(d.x(), d.z())) {
                    waiting++;
                    requestSpawn(id);
                }
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not check the saved spawn of an online player.", e);
            }
        }

        if (waiting != lastWaiting) {
            lastWaiting = waiting;
            if (waiting > 0)
                plugin.getLogger().info("RandomServerSpawn: " + waiting + " online player(s) have a missing or stale saved spawn that could not be re-rolled yet. They will be given a new one in the background as soon as the spawn pool has a spot ready.");
        }
    }

    // The re-roll worker's task for one player
    private void runReroll(UUID id) {
        try {
            final RSS_DatabaseManager.PlayerData got = fn.tryAssign(id, takeWaitMs);
            if (got != null && !stopped)
                handBack(id);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn's re-roll worker hit an unexpected error while giving player " + id + " a new spawn.", e);
        } finally {
            queued.remove(id);
        }
    }

    // After a new spawn was registered, moves the owner to it if they are STILL outside the border
    private void handBack(UUID id) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                // Every step of this task is guarded, because an exception thrown out of a scheduled task is only logged by the scheduler and skips the log line that names the player. The next sweep retries a player who is still outside the border.
                try {
                    final Player p = Bukkit.getPlayer(id);
                    if (p == null || !p.isOnline() || p.getWorld() != serverWorld || p.isDead() || isExempt(p) || isGuarded(id))
                        return;

                    final Location at = p.getLocation();
                    if (!snapNow.outside(at.getX(), at.getZ()))
                        return;

                    final RSS_DatabaseManager.PlayerData now = spawnMap.get(id);
                    if (now == null || isStale(now))
                        return;

                    moveToSpawn(p, now);
                } catch (RuntimeException e) {
                    plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not move player " + id + " to their new spawn after the re-roll. The next sweep retries it.", e);
                }
            });
        } catch (RuntimeException e) {
            // The plugin was disabled
        }
    }

    // Moves every online player who is outside the border back inside
    private void rescuePass(RSS_SpawnFunctions.BorderSnap s) {
        int stuck = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                if (p.getWorld() != serverWorld || p.isDead())
                    continue;

                final Location at = p.getLocation();
                if (!s.outside(at.getX(), at.getZ()) || isExempt(p) || isGuarded(p.getUniqueId()))
                    continue;

                final Dest dest = pickDest(p.getUniqueId(), s);
                if (dest == null) {
                    stuck++;
                    continue;
                }
                // Checks a destination that is the player's own saved spawn, a temporary landing is not a saved spot and is used as it is.
                if (dest.own() != null)
                    moveToSpawn(p, dest.own());
                else
                    moveBack(p, dest.where(), dest.msg(), null);
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not move a player back inside the world border.", e);
            }
        }

        if (stuck != lastStuck) {
            lastStuck = stuck;
            if (stuck > 0)
                plugin.getLogger().warning("RandomServerSpawn found " + stuck + " player(s) outside the world border with no landing available. They were not moved. If this repeats, the world border may be too small or badly placed.");
        }
    }
    // Moves a player who has just joined, or whose rescue teleport has just finished, back inside the border when a border change landed in between. Returns true when it started a move, so a caller can skip a message that is no longer true.
    public boolean rescueJoined(Player p) {
        try {
            if (!p.isOnline() || p.getWorld() != serverWorld || p.isDead() || isExempt(p) || isGuarded(p.getUniqueId()))
                return false;

            // The current snapshot, so a border change that already published is seen
            final RSS_SpawnFunctions.BorderSnap s = snapNow;
            final Location at = p.getLocation();
            if (!s.outside(at.getX(), at.getZ()))
                return false;

            // Same destination order as the rescue pass. With no landing available the player stays and the next sweep retries.
            final Dest dest = pickDest(p.getUniqueId(), s);
            if (dest == null)
                return false;

            // Checks a destination that is the player's own saved spawn, a temporary landing is used as it is.
            if (dest.own() != null)
                moveToSpawn(p, dest.own());
            else
                moveBack(p, dest.where(), dest.msg(), null);
            return true;
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not check whether player " + p.getUniqueId() + " joined outside the world border.", e);
            return false;
        }
    }

    // Picks where a rescued player lands
    private Dest pickDest(UUID id, RSS_SpawnFunctions.BorderSnap s) {
        final RSS_DatabaseManager.PlayerData own = spawnMap.get(id);
        if (own != null && s.blocks().contains(own.x(), own.z()))
            return new Dest(fn.toLocation(own), RSS_SpawnFunctions.msgSpawn, own);

        final PointD ws = spawnLanding();
        if (ws != null)
            return new Dest(new Location(serverWorld, ws.x(), ws.y(), ws.z()), RSS_SpawnFunctions.msgBorder, null);

        final RSS_SpawnPool source = pool;
        final RSS_SpawnFunctions.SpawnPos pooled = source == null ? null : source.peekInside(s);
        if (pooled != null)
            return new Dest(new Location(serverWorld, pooled.x() + 0.5, pooled.y() + 1, pooled.z() + 0.5), RSS_SpawnFunctions.msgBorder, null);

        final PointD origin = originLanding();
        if (origin != null)
            return new Dest(new Location(serverWorld, origin.x(), origin.y(), origin.z()), RSS_SpawnFunctions.msgBorder, null);
        return null;
    }

    // Moves a player who is outside the border to their own saved spawn, checking that the spot can still be stood on.
    private void moveToSpawn(Player p, RSS_DatabaseManager.PlayerData d) {
        if (serverWorld.isChunkLoaded(d.x() >> 4, d.z() >> 4)) {
            final RSS_SpawnFunctions.Stand stand = fn.standSpot(d);
            noteLanding(p, stand);
            moveBack(p, stand.where(), msgFor(stand), null);
            return;
        }
        moveBack(p, fn.toLocation(d), RSS_SpawnFunctions.msgSpawn, d);
    }

    // The text a rescued player sees for a final position
    private static String msgFor(RSS_SpawnFunctions.Stand stand) {
        return stand.isLanding() ? RSS_SpawnFunctions.msgBorder : RSS_SpawnFunctions.msgSpawn;
    }

    // Logs one warning when a stand result is a fallback landing
    private void noteLanding(Player p, RSS_SpawnFunctions.Stand stand) {
        if (stand.isLanding())
            plugin.getLogger().warning("RandomServerSpawn found no safe spot at or near the saved spawn of player " + p.getUniqueId() + " while moving them back inside the world border, so it put them at " + (stand.step() == RSS_SpawnFunctions.StandStep.ORIGIN ? "the surface at the world origin" : "the world spawn") + " instead. That landing was not saved as their spawn.");
    }

    // Teleports a player back inside the border, shielding them from border damage until it completes
    private void moveBack(Player p, Location dest, String msg, RSS_DatabaseManager.PlayerData recheck) {
        final UUID id = p.getUniqueId();
        // The border snapshot a rescue was planned against, so the completion can tell that the border changed while the teleport was in flight
        final RSS_SpawnFunctions.BorderSnap issued = snapNow;
        final Long until = (long) Bukkit.getCurrentTick() + graceTicks;
        guarded.put(id, until);

        final CompletableFuture<Boolean> done;
        try {
            done = p.teleportAsync(dest);
        } catch (RuntimeException e) {
            guarded.remove(id, until);
            throw e;
        }

        done.whenComplete((ok, err) -> {
            try {
                guarded.remove(id, until);
                if (err != null) {
                    plugin.getLogger().log(Level.WARNING, "RandomServerSpawn could not teleport a player back inside the world border.", err);
                    return;
                }
                // F2: the follow-up (the recheck and the message) is handed to the main thread, because this callback may run on another thread and settle reads blocks.
                if (Boolean.TRUE.equals(ok))
                    onMain(() -> {
                        // If the border changed while this teleport was in flight, the landing may now be outside it, and the rescue passes skipped this player while the shield was up. Checks again
                        if (!issued.equals(snapNow) && rescueJoined(p))
                            return;
                        settle(p, msg, recheck);
                    });
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn's rescue teleport callback failed.", e);
            }
        });
    }

    // When the saved spot could not be checked before the teleport (recheck is set), checks it now that the player is there and nudges them once if it is no longer safe.
    private void settle(Player p, String msg, RSS_DatabaseManager.PlayerData recheck) {
        try {
            if (!p.isOnline())
                return;

            if (recheck != null && !isStale(recheck) && fn.isAtColumn(p.getLocation(), recheck)) {
                final RSS_SpawnFunctions.Stand stand = fn.standSpot(recheck);

                if (stand.step() != RSS_SpawnFunctions.StandStep.SAVED && stand.step() != RSS_SpawnFunctions.StandStep.KEPT) {
                    noteLanding(p, stand);
                    try {
                        moveBack(p, stand.where(), msgFor(stand), null);
                        return;
                    } catch (RuntimeException e) {
                        plugin.getLogger().log(Level.WARNING, "RandomServerSpawn could not move player " + p.getUniqueId() + " to a safe spot after the rescue teleport. They stay at their saved spawn.", e);
                    }
                }
            }
            p.sendMessage(msg);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not finish the rescue of player " + p.getUniqueId() + " after the teleport.", e);
        }
    }

    // True while the player's border damage shield is active
    private boolean isGuarded(UUID id) {
        final Long until = guarded.get(id);
        if (until == null)
            return false;
        if (Bukkit.getCurrentTick() < until)
            return true;
        guarded.remove(id, until);
        return false;
    }

    // An instant change of the border size, or the start of a timed one
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBoundsChange(WorldBorderBoundsChangeEvent event) {
        if (event.getWorld() != serverWorld)
            return;

        if (event.getType() == WorldBorderBoundsChangeEvent.Type.STARTED_MOVE) {
            if (!moving)
                plugin.getLogger().warning("The world border is changing gradually. RandomServerSpawn does not support gradual changes.");
            moving = true;
            lastSample = null;
            return;
        }

        moving = false;
        lastSample = null;
        final WorldBorder border = serverWorld.getWorldBorder();
        final Location centre = border.getCenter();
        applyBorder(RSS_SpawnFunctions.BorderSnap.of(centre.getX(), centre.getZ(), event.getNewSize(), border.getMaxCenterCoordinate()));
    }

    // A change of the border center
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCenterChange(WorldBorderCenterChangeEvent event) {
        if (event.getWorld() != serverWorld || moving)
            return;

        final WorldBorder border = serverWorld.getWorldBorder();
        final Location centre = event.getNewCenter();
        applyBorder(RSS_SpawnFunctions.BorderSnap.of(centre.getX(), centre.getZ(), border.getSize(), border.getMaxCenterCoordinate()));
    }

    // The end of a timed border move
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBoundsFinish(WorldBorderBoundsChangeFinishEvent event) {
        if (event.getWorld() != serverWorld)
            return;

        moving = false;
        lastSample = null;
        final WorldBorder border = serverWorld.getWorldBorder();
        final Location centre = border.getCenter();
        applyBorder(RSS_SpawnFunctions.BorderSnap.of(centre.getX(), centre.getZ(), event.getNewSize(), border.getMaxCenterCoordinate()));
    }

    // Cancels world border damage for a player whose rescue teleport is still in flight
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBorderDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.WORLD_BORDER)
            return;
        if (!(event.getEntity() instanceof Player player))
            return;

        final UUID id = player.getUniqueId();
        final Long until = guarded.get(id);
        if (until == null)
            return;

        if (Bukkit.getCurrentTick() < until)
            event.setCancelled(true);
        else
            guarded.remove(id, until);
    }

    // Forgets the shield of a player who quits
    @EventHandler(ignoreCancelled = true)
    public void onQuit(PlayerQuitEvent event) {
        guarded.remove(event.getPlayer().getUniqueId());
    }

    // Reads the overworld spawn point as plain numbers. Main thread.
    private PointD readSpawn() {
        final Location where = serverWorld.getSpawnLocation();
        return new PointD(where.getX(), where.getY(), where.getZ());
    }

    // A point in the world as plain numbers, so the snapshot holds no Bukkit objects
    public record PointD(double x, double y, double z) {
    }

    // Where a rescued player is put
    private record Dest(Location where, String msg, RSS_DatabaseManager.PlayerData own) {
    }
}
