package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.scheduler.BukkitTask;

import java.util.logging.Level;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

// Keeps an immutable snapshot of the world border and of the world spawn, readable from any thread
// S4: new file (verdict V3, bug #13). The login thread must not read the border (a Bukkit world API call), but it needs to know whether a pooled spawn is still inside it. The guard reads the live border on the main thread and publishes it as an immutable BorderSnap, which any thread can read.
// S4: this is the snapshot holder only. B12 (Task 16) adds the border events, the rescue, the damage guard and the re-roll worker to this same class.
// S4: border fix. The guard also keeps a snapshot of the surface at the world origin (originLanding), the temporary landing for a player who cannot be given a random spawn (see RSS_SpawnFunctions.borderFallback).
// S4: border fix 2 (the three-step fallback order). The guard now also answers "where is the world spawn, if it is inside the border" (spawnLanding), next to "where is the world origin surface, if it is inside the border" (originLanding). RSS_SpawnFunctions.borderFallback picks between them in the order the owner asked for: a random spawn inside the border first, then the world spawn when it is inside, and the world origin only when the world spawn is outside.
public class RSS_BorderGuard {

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

    // Stops the refresh timer. Main thread, from onDisable. Safe to call twice.
    public void stop() {
        stopped = true;
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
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

    // The repeating task: re-reads the world spawn and the live border and publishes them
    // S4: it always publishes, even when nothing changed, because publish also nudges the pool's refill. That nudge is cheap (it only scans the few pooled spawns) and it restarts a refill that stopped for any reason.
    // S4: B12 replaces this with event-driven publishing plus a change check, and keeps the timer as a safety net.
    private void refresh() {
        spawnNow = readSpawn();
        publish(fn.liveBorder());

        // S4: border fix. Re-measure the origin surface with every refresh. An exception here must not stop the repeating task from doing its main job above, which is why it is caught on its own.
        try {
            refreshOrigin();
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn could not refresh the world origin for its border fallback.", e);
        }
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

    // Reads the overworld spawn point as plain numbers. Main thread.
    private PointD readSpawn() {
        final Location where = serverWorld.getSpawnLocation();
        return new PointD(where.getX(), where.getY(), where.getZ());
    }
}
