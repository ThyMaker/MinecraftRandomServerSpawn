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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

// Keeps an immutable snapshot of the world border and of the world spawn, readable from any thread
// S4: new file (verdict V3, bug #13). The login thread must not read the border (a Bukkit world API call), but it needs to know whether a pooled spawn is still inside it. The guard reads the live border on the main thread and publishes it as an immutable BorderSnap, which any thread can read.
// S4: this is the snapshot holder only. B12 (Task 16) adds the border events, the rescue, the damage guard and the re-roll worker to this same class.
// S4: border fix. The guard also keeps a snapshot of the surface at the world origin (originLanding), the temporary landing for a player who cannot be given a random spawn (see RSS_SpawnFunctions.borderFallback).
// S4: border fix 2 (the three-step fallback order). The guard now also answers "where is the world spawn, if it is inside the border" (spawnLanding), next to "where is the world origin surface, if it is inside the border" (originLanding). RSS_SpawnFunctions.borderFallback picks between them in the order the owner asked for: a random spawn inside the border first, then the world spawn when it is inside, and the world origin only when the world spawn is outside.
// B12: plan Task 16 turns the guard into the border rescue. It is a Listener now: the three world border events (instant bounds change, centre change, finish of a timed change) run BEFORE the change applies, so the rescue moves players inside the new border in the same tick, before border damage can reach them. A damage guard cancels border damage for a player whose rescue teleport is still in flight, a worker thread (RSS-reroll) replaces the saved spawns of online owners that are missing or outside the border, and the 100-tick timer stays as the safety net and as the retry for everything the events could not finish (decisions D3, D8 and D11, rules R1 to R5).
// B12: threading. The event handlers, the sweep, the rescue and the damage guard run on the main thread. The worker never calls a world API or the Bukkit API except scheduler.runTask (thread-safe), which hands its one teleport to the main thread. The login thread calls only requestSpawn (queues work) and isStale (reads the volatile snapshot).
public class RSS_BorderGuard implements Listener {

    // A point in the world as plain numbers, so the snapshot holds no Bukkit objects
    // S4: the world spawn is stored as numbers because a Location holds a World reference, which the login thread must not touch.
    public record PointD(double x, double y, double z) {}

    // How often the snapshots are refreshed, in ticks (100 ticks is 5 seconds)
    private static final long refreshTicks = 100L;

    private final RandomServerSpawn plugin;
    private final RSS_SpawnFunctions fn;

    // The pool to notify when a new snapshot is published. Set by attach() because the pool is built after the guard.
    private volatile RSS_SpawnPool pool;

    // The latest snapshots. Written on the main thread only, read on any thread, so they are volatile and never null after start().
    private volatile RSS_SpawnFunctions.BorderSnap snapNow;
    private volatile PointD spawnNow;

    // The repeating refresh task, kept so stop() can cancel it
    private BukkitTask refreshTask;

    // The world origin column the temporary fallback lands on: block (0, 0), standing at its centre (the same centring as toLocation)
    // S4: border fix. Fixed on purpose: the request is "the world origin", not the border centre.
    private static final double originX = 0.5;
    private static final double originZ = 0.5;

    // The latest landing on the surface at the world origin, as plain numbers. Null until the first read, and null while the origin column is empty.
    // S4: border fix. Written on the main thread only, read on any thread. The surface height needs a world read, which the login thread must not do, so the main thread reads it ahead of time and the login thread reads this.
    private volatile PointD originNow;

    // Main thread only: true while the origin chunk is being loaded, so only one load is ever requested
    private boolean originLoading;

    // Main thread only: true after the "world origin and world spawn are both outside the border" warning was logged, so it is logged once per episode and not every 5 seconds
    private boolean originWarned;

    // Set by stop(), so a late chunk callback does nothing after the plugin is disabled
    private volatile boolean stopped;

    // Players whose rescue teleport is in flight, with the tick the border damage shield ends at (R2)
    // B12: new. A ConcurrentHashMap because the teleport future may complete on any thread. An entry is removed when the teleport completes, when the player quits, when the cap passes, or when stop() runs.
    private final ConcurrentHashMap<UUID, Long> guarded = new ConcurrentHashMap<>();

    // Players with a re-roll request queued or running, so a player is never queued twice
    // B12: new. The sweep asks again every 5 seconds for every player still waiting, and this set keeps those requests from piling up behind a slow one.
    private final Set<UUID> queued = ConcurrentHashMap.newKeySet();

    // The single re-roll worker thread
    // B12: new. It replaces the saved spawns of online owners in the background (decision D8): it waits for the pool OUTSIDE the registration lock, then registers under it. A daemon thread, so a stuck request can never keep the JVM alive after the server stops. Creating the executor starts no thread, the first request does.
    private final ExecutorService reroll = Executors.newSingleThreadExecutor(task -> {
        final Thread worker = new Thread(task, "RSS-reroll");
        worker.setDaemon(true);
        return worker;
    });

    // Main thread only: true while a gradual (timed) border move is in progress (R5)
    private boolean moving;

    // Main thread only: the live border as the last sweep sampled it during a gradual move. Two equal samples in a row mean the move is over.
    private RSS_SpawnFunctions.BorderSnap lastSample;

    // Main thread only: how many players the last rescue pass could not move, and how many online players the last sweep found without a valid spawn
    // B12: new. They exist only so a count is logged when it CHANGES. A border too small to hold the zones leaves the same players waiting every 5 seconds, and that must not log every 5 seconds.
    private int lastStuck;
    private int lastWaiting;

    // Where a rescued player is put, and the text they get
    private record Dest(Location where, String msg) {}

    public RSS_BorderGuard(RandomServerSpawn plugin, RSS_SpawnFunctions fn) {
        this.plugin = plugin;
        this.fn = fn;
    }

    // Links the pool. Called once after both objects exist, which breaks the construction cycle (the pool takes the guard's snapshot, the guard notifies the pool).
    public void attach(RSS_SpawnPool pool) {
        this.pool = pool;
    }

    // Takes the first snapshots and starts the refresh timer. Main thread, from onEnable, BEFORE the pool starts, because the pool's first attempt reads snap().
    // S4: the first snapshots are taken synchronously, so no thread can ever see a null snapshot.
    // S4: deferred from Task 10 (its ruling 4): warn once, here, when minGap is so large that no second spawn can ever fit inside the border. Two spawns are accepted when they are at least minGap apart on the X axis OR on the Z axis, which needs a side of at least minGap + 1 whole blocks.
    public void start() {
        final RSS_SpawnFunctions.BorderSnap first = fn.liveBorder();
        snapNow = first;
        spawnNow = readSpawn();

        final RSS_SpawnFunctions.Bounds area = first.blocks();
        if (!area.isEmpty()) {
            final long width = (long) area.maxX() - area.minX() + 1;
            final long depth = (long) area.maxZ() - area.minZ() + 1;
            if (Math.max(width, depth) <= minGap)
                plugin.getLogger().warning("Setting spawn.minGap (" + minGap + ") is not smaller than the world border (" + Math.max(width, depth) + " blocks across), so no second random spawn can fit and only the first new player gets one. Later new players get the default spawn for their session. Make the border larger or lower spawn.minGap (it must stay at least protection.radius).");
        }

        refreshTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> refresh(), refreshTicks, refreshTicks);

        // S4: border fix. The first origin landing is requested here, so it is usually ready before the first player joins. The fallback is a safety net, so a failure to read it must never stop the plugin from enabling.
        try {
            refreshOrigin();
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not read the world origin for its border fallback. The fallback is unavailable until the next refresh.", e);
        }
    }

    // Stops the refresh timer, the re-roll worker and every damage shield. Main thread, from onDisable. Safe to call twice.
    // B12: also ends the RSS-reroll worker. shutdownNow interrupts a worker that is waiting for the pool (take then returns null and the request ends quietly, leaving the entry stale), and the short wait lets a task that is already inside tryRegister finish. That is S3's ordering rule: stop() runs BEFORE the database flush in onDisable, so no re-roll can queue an insert after the flush has begun. The shield map and the request set are emptied, so nothing is shielded or queued after the plugin is disabled.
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

    // The latest border snapshot. Any thread.
    public RSS_SpawnFunctions.BorderSnap snap() {
        return snapNow;
    }

    // The latest world spawn exactly as the server reports it (a block corner). Any thread.
    // S4: border fix 2. The fallback does not use this raw point as a landing, because a player standing on a block corner overlaps four columns. It uses spawnLanding below, which is this point centred on its block and checked against the border.
    public PointD worldSpawn() {
        return spawnNow;
    }

    // Centres a block coordinate on its block, for example 14 becomes 14.5 and -3 becomes -2.5 (block -3 spans -3 up to -2)
    // S4: border fix 2. The same centring toLocation uses for saved spawns (x + 0.5), written with floor so a negative or fractional value still lands in the middle of the block it belongs to.
    private static double centre(double v) {
        return Math.floor(v) + 0.5;
    }

    // The landing at the world spawn, or null when the world spawn is outside the world border. Any thread.
    // S4: border fix 2 (step two of the fallback order: a random spawn inside the border, else the world spawn when it is inside). The point is centred on its block and tested with the exact double test (the one that decides a player is outside), against the CURRENT snapshot on every read, so a spawn that was inside when it was read is never handed out after the border moved away from it.
    // S4: the height is the world spawn's own y, as the server reports it. It is not re-measured: a world spawn is a point the server owner chose and vanilla places players there without checking it either.
    // S4: a null result is exactly the "world spawn is outside the border" condition. borderFallback only reaches for the world origin when this returns null, which is how "the origin is used only if the world spawn is outside the border" is enforced.
    public PointD spawnLanding() {
        final PointD spawn = spawnNow;
        if (spawn == null)
            return null;

        final double landX = centre(spawn.x());
        final double landZ = centre(spawn.z());
        return snapNow.outside(landX, landZ) ? null : new PointD(landX, spawn.y(), landZ);
    }

    // The temporary landing on the surface at the world origin, or null when there is none. Any thread.
    // S4: border fix 2. This is the LAST step of the fallback order. borderFallback only asks for it when the world spawn is outside the border (spawnLanding returned null), so a world spawn inside the border is never passed over for the origin.
    // S4: border fix. It is checked against the CURRENT border snapshot on every read, so a landing that was valid when it was measured is never handed out after the border moved away from the origin. Null means "no safe fallback": the origin column is outside the border, or it is empty (void), or it has not been read yet.
    // S4: the height is the column's highest motion-blocking block plus one (the same rule the spawn pool uses), measured by refreshOrigin. It is not checked for hazards: the plan treats this fallback as a last resort for a degenerate border that the owner should fix.
    public PointD originLanding() {
        final PointD landing = originNow;
        if (landing == null)
            return null;
        return snapNow.outside(landing.x(), landing.z()) ? null : landing;
    }

    // Publishes a new border snapshot and tells the pool. Main thread.
    // S4: the pool drops pooled spawns outside the new snapshot and wakes its refill. B12 calls this from the border events as well.
    public void publish(RSS_SpawnFunctions.BorderSnap s) {
        snapNow = s;
        final RSS_SpawnPool target = pool;
        if (target != null)
            target.onBoundsChanged();
    }

    // The repeating task, every 100 ticks: the safety net under the border events, and the retry for everything the events could not finish
    // S4: it re-reads the world spawn and the live border and publishes them. It always publishes, even when nothing changed, because publish also nudges the pool's refill. That nudge is cheap (it only scans the few pooled spawns) and it restarts a refill that stopped for any reason.
    // B12: now also (1) notices a border change that raised no event (for example WorldBorder#reset, a real-server check) by comparing the live border with the snapshot, (2) handles a gradual border move (R5): while a move is in progress it only samples, and one pass runs when the move finishes or settles, (3) retries the rescue for players who had no destination or whose teleport failed, and (4) asks for a new spawn for every online player whose saved spawn is missing or outside the border (D8, only online owners, so offline owners are never touched).
    // B12: every pass goes through applyBorder, the same path the events use, so the timer and the events can never behave differently. Keep the name: test harnesses call this method by reflection.
    private void refresh() {
        final RSS_SpawnFunctions.BorderSnap live = fn.liveBorder();

        // R5: during a gradual move only sample. Two equal samples in a row mean the move is over even if its finish event never came.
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
            plugin.getLogger().info("RandomServerSpawn found the world border different from its last snapshot at the periodic check (a change that raised no border event, or an event that was cancelled), so it refreshed the snapshot.");
        applyBorder(live);
    }

    // Makes a border snapshot the current one and acts on it: publish it, re-measure the origin, move players who are outside it back in, and ask for new spawns
    // B12: new. The one path for every trigger (the three border events, the sweep and a settled gradual move). Main thread. For an event the snapshot is the PROSPECTIVE border, because the events run before the change applies, so the rescue puts players inside the new border before border damage can reach them.
    // B12: ruling (the plan lists the sweep's steps in a different order, the set of steps is the same). The world spawn is re-read first, a cheap main-thread read that loads no chunk, so a /setworldspawn made less than 5 seconds ago is honoured too. publish comes before the rescue because spawnLanding and originLanding test against the published snapshot.
    // B12: refreshOrigin is also called on the event path (not only in the sweep), so the origin landing is measured against the new border before the rescue needs it. It reads the origin column when its chunk is loaded and only requests the chunk asynchronously otherwise, so it never loads a chunk synchronously.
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

    // Measures the surface at the world origin, loading its chunk first only when there is nothing to go on. Main thread.
    // S4: border fix. Cheap in the normal case: when the origin chunk is loaded it is a single height read. When the chunk is not loaded and a landing is already known, the known value is kept (an unloaded chunk cannot change). Only when nothing is known yet does it request the chunk, once, and the answer is read in the callback on the main thread. It takes no chunk ticket, so it can never collide with the spawn pool's one-ticket-per-chunk rule on a small border, where the pool's candidates crowd around the origin.
    // S4: it also logs, once per episode, the one case nothing can fix: both the world spawn and the world origin are outside the border, so a player who cannot get a random spawn has no safe landing at all. That is a border set up wrongly, and the admin needs to know.
    private void refreshOrigin() {
        final RSS_SpawnFunctions.BorderSnap now = snapNow;
        final boolean originOut = now.outside(originX, originZ);
        final PointD spawn = spawnNow;
        // S4: border fix 2. Tested at the centred landing point, the same point spawnLanding tests, so this warning appears exactly when borderFallback has no world spawn landing AND no origin landing to offer (a corner just outside the border can have its centre inside).
        final boolean spawnOut = now.outside(centre(spawn.x()), centre(spawn.z()));

        if (originOut && spawnOut) {
            if (!originWarned) {
                originWarned = true;
                plugin.getLogger().warning("The world border excludes both the world spawn and the world origin, so RandomServerSpawn has no fallback landing. A player who cannot be given a random spawn will be placed at the default spawn outside the border, where border damage can kill them over and over. Move or enlarge the world border so it contains the world origin (0, 0).");
            }
        } else {
            originWarned = false;
        }

        // The origin is outside the border, so it cannot be a landing (originLanding also refuses it on every read).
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

    // Reads the surface at the world origin and returns it as a landing, or null when the column is empty (void). Main thread, normally with the chunk loaded.
    private PointD readOrigin() {
        final int groundY = serverWorld.getHighestBlockYAt(0, 0, HeightMap.MOTION_BLOCKING);

        // An empty column reads as one block below the world, which would put the player at the bottom of the void.
        if (groundY < serverWorld.getMinHeight())
            return null;
        return new PointD(originX, groundY + 1, originZ);
    }

    // Runs a task on the main thread: directly when already there, otherwise through the scheduler. Does nothing once the guard is stopped.
    // S4: border fix. Same pattern as the spawn pool's onMain: a chunk future may complete on any thread.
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
            // The plugin was disabled meanwhile, so dropping the task is safe.
        }
    }

    // True when the player may ignore the border rescue
    // B12: new (decision R4). The single predicate for the exemption: a holder of the bypass permission is never moved by the rescue. The join rule and the respawn override apply to everyone, so they do not call it.
    public boolean isExempt(Player p) {
        return p.hasPermission(bypassPerm);
    }

    // True when a saved spawn lies outside the current border, so it can no longer be used. Pure and any thread.
    // B12: new. It uses the whole-block box (the same test that chooses spawns), so a spawn that is only partly inside a fractional border counts as stale, which is the safe side.
    public boolean isStale(RSS_DatabaseManager.PlayerData d) {
        return !snapNow.blocks().contains(d.x(), d.z());
    }

    // Asks the worker to create the missing row, or replace the stale one, of a player. Any thread, never blocks.
    // B12: new (decisions D3 and D8). The join handler calls it for a returning player who stays where they logged out (so the login never waits), and the sweep calls it for every online player who needs one. A player is queued at most once at a time.
    public void requestSpawn(UUID id) {
        if (stopped || id == null)
            return;
        if (!queued.add(id))
            return;
        try {
            reroll.execute(() -> runReroll(id));
        } catch (RejectedExecutionException e) {
            // The worker was stopped meanwhile.
            queued.remove(id);
        }
    }

    // Asks for a new spawn for every online player whose saved spawn is missing or outside the snapshot. Main thread.
    // B12: new (decision D8, option A). Only ONLINE players are looked at, so an offline owner's stale spawn is untouched until their next join, and nothing is scanned at startup. It reads only the map and the snapshot, so it makes no world call however many players or entries there are.
    // B12: the count of waiting players is logged only when it changes, so a pool that stays empty does not log every 5 seconds (the "could not be re-rolled yet" line).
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
                plugin.getLogger().info("RandomServerSpawn: " + waiting + " online player(s) have a missing or stale saved spawn that could not be re-rolled yet. They are given a new one in the background as soon as the spawn pool has a spot ready, and the request is repeated every 5 seconds.");
        }
    }

    // The re-roll worker's task for one player. Runs on the RSS-reroll thread.
    // B12: new. tryAssign waits for the pool outside the registration lock (at most takeWaitMs) and then registers under it, replacing a stale entry and queueing the insert inside the same lock hold. When the pool has nothing, the entry stays as it is and the next sweep asks again. It is silent on purpose, see tryAssign.
    private void runReroll(UUID id) {
        try {
            final RSS_DatabaseManager.PlayerData got = fn.tryAssign(id, takeWaitMs);
            if (got != null && !stopped)
                handBack(id);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn's re-roll worker hit an unexpected error while giving player " + id + " a new spawn. The request ends, and the next sweep tries again.", e);
        } finally {
            queued.remove(id);
        }
    }

    // After a new spawn was registered, moves the owner to it if they are STILL outside the border
    // B12: new (decision D8). One task for the main thread. It re-checks everything at that moment: the player is online, in the overworld, alive, not exempt (R4), not already being rescued, still outside the border, and the entry is still valid. A player who is inside is not moved, the new spawn only changes their respawn point. The worker itself never calls a Bukkit API other than runTask.
    // B12: the teleport goes through moveBack, so it is shielded from border damage like a rescue (the player is outside the border, so border damage is exactly the risk).
    private void handBack(UUID id) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                final Player p = Bukkit.getPlayer(id);
                if (p == null || !p.isOnline() || p.getWorld() != serverWorld || p.isDead() || isExempt(p) || isGuarded(id))
                    return;

                final Location at = p.getLocation();
                if (!snapNow.outside(at.getX(), at.getZ()))
                    return;

                final RSS_DatabaseManager.PlayerData now = spawnMap.get(id);
                if (now == null || isStale(now))
                    return;
                moveBack(p, fn.toLocation(now), RSS_SpawnFunctions.msgSpawn);
            });
        } catch (RuntimeException e) {
            // The plugin was disabled meanwhile, so dropping the task is safe.
        }
    }

    // Moves every online player who is outside the border back inside. Main thread.
    // B12: new (decisions R1, R2 and R4, rule D11). A player is skipped when they are in another world, dead (the respawn handler covers them), inside the border (the exact double test, so a player in the outer band of a fractional border is never moved), a holder of the bypass permission (R4), or already being rescued. The cheap checks come first, so a sweep over many players that are all inside the border does no permission lookup.
    // B12: no chunk is ever loaded or ticketed here (one ticket per plugin per chunk belongs to the pool), and no world block is read. A player with no destination is counted for one log line and retried by the next sweep.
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
                moveBack(p, dest.where(), dest.msg());
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not move a player back inside the world border.", e);
            }
        }

        if (stuck != lastStuck) {
            lastStuck = stuck;
            if (stuck > 0)
                plugin.getLogger().warning("RandomServerSpawn found " + stuck + " player(s) outside the world border with no landing available (their saved spawn is outside it, the world spawn and the world origin are outside it or unusable, and the spawn pool has nothing ready yet), so they were not moved and take border damage. They are retried every 5 seconds. If this repeats, the world border may be too small or badly placed.");
        }
    }

    // Picks where a rescued player lands: the first tier that exists (R1, with D11's origin as the last tier)
    // B12: new. Tier 1: their own saved spawn when it is inside the border (SPAWN text). Tier 2: the world spawn, centred on its block, when it is inside the border (BORDER text). Tier 3: a ready spot from the pool, centred (BORDER text). Tier 4: the surface at the world origin, only reached when the world spawn is outside the border (BORDER text). Null when none exists.
    // B12: tiers 2 and 4 read the published snapshot, so the caller publishes before calling this. A destination is not re-validated here (no synchronous chunk work for a whole group in one tick). Tiers 2 to 4 are temporary landings: the player's own new spawn is made in the background and they are not moved again, because they are already inside.
    private Dest pickDest(UUID id, RSS_SpawnFunctions.BorderSnap s) {
        final RSS_DatabaseManager.PlayerData own = spawnMap.get(id);
        if (own != null && s.blocks().contains(own.x(), own.z()))
            return new Dest(fn.toLocation(own), RSS_SpawnFunctions.msgSpawn);

        final PointD ws = spawnLanding();
        if (ws != null)
            return new Dest(new Location(serverWorld, ws.x(), ws.y(), ws.z()), RSS_SpawnFunctions.msgBorder);

        final RSS_SpawnPool source = pool;
        final RSS_SpawnFunctions.SpawnPos pooled = source == null ? null : source.peekInside(s);
        if (pooled != null)
            return new Dest(new Location(serverWorld, pooled.x() + 0.5, pooled.y() + 1, pooled.z() + 0.5), RSS_SpawnFunctions.msgBorder);

        final PointD origin = originLanding();
        if (origin != null)
            return new Dest(new Location(serverWorld, origin.x(), origin.y(), origin.z()), RSS_SpawnFunctions.msgBorder);
        return null;
    }

    // Teleports a player back inside the border, shielding them from border damage until it completes (R2)
    // B12: new. The shield ends when the teleport completes, when the player quits, or after graceTicks, whichever comes first. A teleport that fails (another plugin cancelled it, the player is riding something) removes the shield and is retried by the next sweep. The message is sent only when the teleport succeeded, and on the main thread (the future may complete on any thread). Exceptions in the completion callback would vanish silently, so it catches and logs them.
    // B12: remove(id, until) removes the shield only if it is still the one this call put there, so a later rescue's shield is never cancelled by an older teleport finishing.
    private void moveBack(Player p, Location dest, String msg) {
        final UUID id = p.getUniqueId();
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
                if (Boolean.TRUE.equals(ok))
                    onMain(() -> {
                        if (p.isOnline())
                            p.sendMessage(msg);
                    });
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn's rescue teleport callback failed.", e);
            }
        });
    }

    // True while the player's border damage shield is active. An expired shield is removed here.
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
    // B12: new. Runs at MONITOR, so every other plugin has had its say, and BEFORE the change applies, so it reads only the event's values and the current border. Other worlds are ignored.
    // B12: R5. A timed change is not supported: warn once per move, pause the timer's comparison, and make one pass when it finishes or settles (see refresh and onBoundsFinish). An instant change clears any move in progress and acts at once.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBoundsChange(WorldBorderBoundsChangeEvent event) {
        if (event.getWorld() != serverWorld)
            return;

        if (event.getType() == WorldBorderBoundsChangeEvent.Type.STARTED_MOVE) {
            if (!moving)
                plugin.getLogger().warning("The world border is changing gradually. RandomServerSpawn does not support gradual changes, so it waits until the move finishes (or stops changing) and then makes one pass to move players back inside. Players outside the moving border take border damage until then.");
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

    // A change of the border centre
    // B12: new. The prospective border is built from the event's new centre and the current size. While a gradual move is in progress the event is ignored, because the size is still changing: the settle pass uses the final live border, which includes this centre.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCenterChange(WorldBorderCenterChangeEvent event) {
        if (event.getWorld() != serverWorld || moving)
            return;

        final WorldBorder border = serverWorld.getWorldBorder();
        final Location centre = event.getNewCenter();
        applyBorder(RSS_SpawnFunctions.BorderSnap.of(centre.getX(), centre.getZ(), border.getSize(), border.getMaxCenterCoordinate()));
    }

    // The end of a timed border move
    // B12: new. It acts whether or not the start was seen. The border is built from the event's final size and the current centre, so it is right whether or not the live size has already reached its final value when this event fires. This event is not Cancellable in the Paper API, so ignoreCancelled has no effect here and is kept only to follow the plan.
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

    // Cancels world border damage for a player whose rescue teleport is still in flight (R2)
    // B12: new. HIGHEST priority so it runs after the plugins that change damage, and it cancels only border damage to a shielded player before the shield's cap. Past the cap the shield is dropped and the damage is not cancelled, so a teleport that never completes can never make a player immune.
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
    // B12: new. The rescue teleport can never complete for a player who is gone, so the shield would only linger until its cap.
    @EventHandler(ignoreCancelled = true)
    public void onQuit(PlayerQuitEvent event) {
        guarded.remove(event.getPlayer().getUniqueId());
    }

    // Reads the overworld spawn point as plain numbers. Main thread.
    private PointD readSpawn() {
        final Location where = serverWorld.getSpawnLocation();
        return new PointD(where.getX(), where.getY(), where.getZ());
    }
}
