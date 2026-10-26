package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.scheduler.BukkitTask;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

// Keeps an immutable snapshot of the world border and of the world spawn, readable from any thread
// S4: new file (verdict V3, bug #13). The login thread must not read the border (a Bukkit world API call), but it needs to know whether a pooled spawn is still inside it. The guard reads the live border on the main thread and publishes it as an immutable BorderSnap, which any thread can read.
// S4: this is the snapshot holder only. B12 (Task 16) adds the border events, the rescue, the damage guard and the re-roll worker to this same class.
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
    }

    // Stops the refresh timer. Main thread, from onDisable. Safe to call twice.
    public void stop() {
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
    }

    // The latest border snapshot. Any thread.
    public RSS_SpawnFunctions.BorderSnap snap() {
        return snapNow;
    }

    // The latest world spawn. Any thread. B12 uses it as a fallback landing for players outside a shrunk border.
    public PointD worldSpawn() {
        return spawnNow;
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
    }

    // Reads the overworld spawn point as plain numbers. Main thread.
    private PointD readSpawn() {
        final Location where = serverWorld.getSpawnLocation();
        return new PointD(where.getX(), where.getY(), where.getZ());
    }
}
