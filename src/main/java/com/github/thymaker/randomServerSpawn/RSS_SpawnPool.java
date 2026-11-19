package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.block.Biome;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

// The pool of ready, verified random spawns
public class RSS_SpawnPool {

    // How long the pool pauses after maxTries failed attempts in a row, in ticks
    private static final long pauseTicks = 600L;

    // F5: the least time between two "still failing" reminder lines in the log, in ticks (12000 ticks is 10 minutes).
    // Why: on a border that stays too small or crowded the pool pauses every 650 ticks or so for as long as the problem lasts, so the first pause of a streak is logged in full and later pauses only get one short reminder per this interval, which keeps the log bounded.
    private static final long reminderTicks = 12000L;

    // The longest a waiting take sleeps before it looks at the running and paused flags again
    private static final long sliceMs = 50L;

    // What one finished attempt reports back to endAttempt
    private static final int resultMiss = 0;
    private static final int resultHit = 1;
    private static final int resultHanded = 2;

    private final RandomServerSpawn plugin;
    private final RSS_SpawnFunctions fn;

    // Where the pool reads the current world border from
    private final Supplier<RSS_SpawnFunctions.BorderSnap> snapSource;

    // The ready spawns
    private final LinkedBlockingQueue<RSS_SpawnFunctions.SpawnPos> queue = new LinkedBlockingQueue<>();

    // True while a "top the pool up" task is already queued for the main thread
    private final AtomicBoolean kickQueued = new AtomicBoolean(false);

    // Every chunk this pool holds a plugin ticket on right now
    private final List<Chunk> heldChunks = new ArrayList<>();

    // Per ground biome
    private final Map<Biome, int[]> exitStats = new LinkedHashMap<>();

    // True between start() and stop()
    private volatile boolean running;

    // True while the pool is pausing after too many misses
    private volatile boolean paused;

    // True while one attempt is in flight
    private boolean inFlight;

    // Failed attempts in a row since the last hit or pause
    private int missCount;

    // The task that ends the current pause, kept so stop() can cancel it
    private BukkitTask pauseTask;

    // How many exit checks have run in total
    private int exitChecks;

    // The border snapshot the pool saw last
    private RSS_SpawnFunctions.BorderSnap lastSnap;

    // How many pauses in a row the pool has had since it last found a spawn or saw the border change
    private int pausesRow;

    // The tick of the last full warning or reminder about the current streak
    private long noteTick;

    public RSS_SpawnPool(RandomServerSpawn plugin, RSS_SpawnFunctions fn, Supplier<RSS_SpawnFunctions.BorderSnap> snap) {
        this.plugin = plugin;
        this.fn = fn;
        this.snapSource = snap;
    }

    // The registry name of a biome for the log
    private static String biomeName(Biome b) {
        final NamespacedKey key = Registry.BIOME.getKey(b);
        return key == null ? String.valueOf(b) : key.toString();
    }

    // Starts filling the pool
    public void start() {
        running = true;
        paused = false;

        // Remember the border the pool starts with and begin with a clean failure streak.
        lastSnap = snapSource.get();
        pausesRow = 0;
        refill();
    }

    // Stops the pool for good
    public void stop() {
        running = false;
        if (pauseTask != null) {
            pauseTask.cancel();
            pauseTask = null;
        }
        releaseAll();
        queue.clear();
    }

    // Takes one ready spawn, waiting up to waitMs for one
    public RSS_SpawnFunctions.SpawnPos take(long waitMs) {
        final boolean onMain = Bukkit.isPrimaryThread();
        final long endNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, waitMs));
        try {
            while (true) {
                RSS_SpawnFunctions.SpawnPos got = queue.poll();
                if (got == null) {
                    if (!running || paused || onMain)
                        return null;

                    // The pool is empty
                    kick();
                    final long leftNs = endNs - System.nanoTime();
                    if (leftNs <= 0)
                        return null;
                    got = queue.poll(Math.min(leftNs, TimeUnit.MILLISECONDS.toNanos(sliceMs)), TimeUnit.NANOSECONDS);
                    if (got == null)
                        continue;
                }

                // The pool is below its target
                kick();
                if (inside(got))
                    return got;
                // Outside the current border: drop it and look at the next one.
            }
        } catch (InterruptedException e) {
            // An interrupted login gives up quietly and keeps its interrupt flag for whoever called it.
            Thread.currentThread().interrupt();
            return null;
        }
    }

    // Puts an unused candidate back
    public void giveBack(RSS_SpawnFunctions.SpawnPos p) {
        if (p == null || !running || !inside(p))
            return;
        if (!queue.contains(p))
            queue.offer(p);
    }

    // Takes one ready spawn without ever waiting
    public RSS_SpawnFunctions.SpawnPos poll() {
        while (true) {
            final RSS_SpawnFunctions.SpawnPos got = queue.poll();
            kick();
            if (got == null)
                return null;
            if (inside(got))
                return got;
        }
    }

    // Looks at a ready spawn that is inside the given border snapshot
    public RSS_SpawnFunctions.SpawnPos peekInside(RSS_SpawnFunctions.BorderSnap s) {
        for (RSS_SpawnFunctions.SpawnPos p : queue) {
            if (s.blocks().contains(p.x(), p.z()))
                return p;
        }
        return null;
    }

    // Drops pooled spawns that are outside the current border, ends a pause when the border really changed, and wakes the refill
    public void onBoundsChanged() {
        final RSS_SpawnFunctions.BorderSnap now = snapSource.get();
        queue.removeIf(p -> !now.blocks().contains(p.x(), p.z()));

        if (running && !now.equals(lastSnap)) {
            lastSnap = now;
            final boolean wasPaused = paused;

            // Cancel the scheduled end of the pause so it does not run a second refill later.
            if (pauseTask != null) {
                pauseTask.cancel();
                pauseTask = null;
            }
            paused = false;

            // The new border gets a full maxTries
            missCount = 0;
            pausesRow = 0;
            if (wasPaused)
                plugin.getLogger().info("The world border changed, so RandomServerSpawn's spawn pool ended its pause early and is searching again.");
        }
        refill();
    }

    // Asks the main thread to top the pool up
    private void kick() {
        if (!running)
            return;
        if (!kickQueued.compareAndSet(false, true))
            return;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                kickQueued.set(false);
                refill();
            });
        } catch (RuntimeException e) {
            kickQueued.set(false);
        }
    }

    // Starts one attempt if the pool is running, not paused, has no attempt in flight, and is below its target
    private void refill() {
        if (!running || inFlight || paused)
            return;
        if (queue.size() >= poolSize)
            return;

        inFlight = true;
        try {
            startAttempt();
        } catch (RuntimeException e) {
            // Anything thrown before the chunk request was registered ends the attempt as a miss, so the pool can never stay stuck with inFlight set.
            complain(e);
            endAttempt(false);
        }
    }

    private void startAttempt() {
        final RSS_SpawnFunctions.BorderSnap now = snapSource.get();
        final int[] col = fn.randomColumn(now.blocks());

        // An empty border box has no column to pick: count a miss and let the pause logic handle it.
        if (col == null) {
            endAttempt(false);
            return;
        }

        final int bx = col[0];
        final int bz = col[1];
        final CompletableFuture<Chunk> load = serverWorld.getChunkAtAsync(bx >> 4, bz >> 4);

        // Which thread completes the future is a real-server check
        load.whenComplete((chunk, err) -> onMain(() -> afterCentre(chunk, err, bx, bz)));
    }

    private void afterCentre(Chunk chunk, Throwable err, int bx, int bz) {
        if (!running)
            return;

        int result = resultMiss;
        try {
            if (err == null && chunk != null) {
                hold(chunk);
                final RSS_SpawnFunctions.SpawnPos cand = fn.checkColumn(bx, bz);
                if (cand != null && inside(cand) && fn.isFreeSpot(cand, null)) {
                    if (fn.needsExitCheck(cand)) {
                        // Only a candidate that already passed everything else pays for the four extra chunks of the walk-out check.
                        result = resultHanded;
                        startPhaseTwo(cand);
                    } else {
                        result = offer(cand) ? resultHit : resultMiss;
                    }
                }
            }
        } catch (RuntimeException e) {
            complain(e);
            result = resultMiss;
        } finally {
            if (result != resultHanded)
                releaseAll();
        }

        if (result != resultHanded)
            endAttempt(result == resultHit);
    }

    // Request the other chunks the walk-out check reads.
    private void startPhaseTwo(RSS_SpawnFunctions.SpawnPos cand) {
        final List<int[]> plus = fn.exitChunks(cand);
        final List<CompletableFuture<Chunk>> loads = new ArrayList<>();
        for (int i = 1; i < plus.size(); i++)
            loads.add(serverWorld.getChunkAtAsync(plus.get(i)[0], plus.get(i)[1]));

        CompletableFuture.allOf(loads.toArray(new CompletableFuture<?>[0])).whenComplete((v, err) -> onMain(() -> afterExit(cand, loads, err)));
    }

    // Every chunk of the plus is loaded
    private void afterExit(RSS_SpawnFunctions.SpawnPos cand, List<CompletableFuture<Chunk>> loads, Throwable err) {
        if (!running)
            return;

        boolean hit = false;
        try {
            if (err == null) {
                for (CompletableFuture<Chunk> f : loads)
                    hold(f.join());

                // The biome is read only for the statistics
                final Biome ground = serverWorld.getBiome(cand.x(), cand.y(), cand.z());
                final boolean walkable = fn.checkExit(cand);
                countExit(ground, walkable);
                if (walkable)
                    hit = offer(cand);
            }
        } catch (RuntimeException e) {
            complain(e);
            hit = false;
        } finally {
            releaseAll();
        }
        endAttempt(hit);
    }

    // Adds a spawn to the pool if it still fits
    private boolean offer(RSS_SpawnFunctions.SpawnPos c) {
        if (!inside(c))
            return false;
        if (queue.size() >= poolSize)
            return true;
        if (queue.contains(c))
            return false;
        queue.offer(c);
        return true;
    }

    // True when the spawn's column is inside the current border snapshot
    private boolean inside(RSS_SpawnFunctions.SpawnPos p) {
        return snapSource.get().blocks().contains(p.x(), p.z());
    }

    // Ends the current attempt and schedules the next one, or pauses after maxTries misses in a row
    private void endAttempt(boolean hit) {
        inFlight = false;
        if (!running)
            return;

        if (hit) {
            // Tell the admin once that a failing streak is over, then start counting a new streak from zero
            if (pausesRow > 0) {
                plugin.getLogger().info("RandomServerSpawn's spawn pool found a free safe spawn again after " + pausesRow + " pause(s) in a row.");
                pausesRow = 0;
            }
            missCount = 0;
        } else if (++missCount >= maxTries) {
            pause();
            return;
        }

        if (queue.size() >= poolSize)
            return;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> refill());
        } catch (RuntimeException e) {
            // The plugin was disabled meanwhile, nothing more to do
        }
    }

    // Pauses the refill for pauseTicks and logs why
    private void pause() {
        paused = true;
        missCount = 0;

        // Log the first pause of a failing streak in full
        pausesRow++;
        if (pausesRow == 1) {
            plugin.getLogger().warning("RandomServerSpawn made " + maxTries + " attempts in a row without finding a free safe spawn inside the world border, so the spawn pool is pausing for 30 seconds. While it is paused, a new player gets the default spawn for that session and nothing is saved, and a returning player stays where they logged out. Their next join tries again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
            noteTick = Bukkit.getCurrentTick();
        } else if (Bukkit.getCurrentTick() - noteTick >= reminderTicks) {
            plugin.getLogger().info("RandomServerSpawn's spawn pool is still failing: " + pausesRow + " pauses in a row, and no free safe spawn has been found inside the world border. New players will keep getting the default spawn for their session and nothing is saved.");
            noteTick = Bukkit.getCurrentTick();
        }
        try {
            pauseTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                pauseTask = null;
                paused = false;
                refill();
            }, pauseTicks);
        } catch (RuntimeException e) {
            paused = false;
        }
    }

    // Runs a task on the main thread: directly when already there, otherwise through the scheduler. Does nothing when the pool is stopped
    private void onMain(Runnable task) {
        if (!running)
            return;
        if (Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (RuntimeException e) {
            // The plugin was disabled meanwhile. stop() already removed the tickets, so dropping the task is safe
        }
    }

    // Takes a plugin chunk ticket and remembers it so releaseAll can remove it
    private void hold(Chunk c) {
        if (c.addPluginChunkTicket(plugin))
            heldChunks.add(c);
    }

    // Removes every ticket this pool holds
    private void releaseAll() {
        for (Chunk c : heldChunks) {
            try {
                c.removePluginChunkTicket(plugin);
            } catch (RuntimeException e) {
                complain(e);
            }
        }
        heldChunks.clear();
    }

    // Counts one exit check for a biome, and logs the running totals every 100 checks
    private void countExit(Biome ground, boolean walkable) {
        final int[] counts = exitStats.computeIfAbsent(ground, k -> new int[2]);
        counts[0]++;
        if (!walkable)
            counts[1]++;
        exitChecks++;

        if (exitChecks % 100 != 0)
            return;

        final StringBuilder line = new StringBuilder("Exit check (" + exitChecks + " checks so far): ");
        boolean first = true;
        for (Map.Entry<Biome, int[]> e : exitStats.entrySet()) {
            if (!first)
                line.append(", ");
            first = false;
            line.append(biomeName(e.getKey())).append(" rejected ").append(e.getValue()[1]).append(" of ").append(e.getValue()[0]);
        }
        line.append(". A biome that is rejected most of the time starves the pool: add it to spawn.rayExemptBiomes to skip the check there.");
        plugin.getLogger().info(line.toString());
    }

    // Logs an unexpected exception from the refill chain with its stack trace
    private void complain(Throwable t) {
        plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn's spawn pool hit an unexpected error while checking a spawn. The attempt counts as a miss and the pool keeps running.", t);
    }
}
