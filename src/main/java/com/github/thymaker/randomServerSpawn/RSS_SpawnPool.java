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
// S4: new file (verdict V3, bug #13, decision D3, decision D10 part 2). Spawn searching used to run on the async login thread, which read blocks, biomes and the border from a thread Bukkit does not support, and it held the registration lock for the whole search. All world work now happens HERE, on the main thread, using async chunk loads (so chunk generation never stalls a tick), and the login thread only takes a finished spawn out of a queue. The login thread therefore touches no world API at all.
// S4: threading rules. Every field marked "main thread only" below is read and written only by the main thread (the refill chain and its callbacks), so it needs no lock. The queue, running, paused and kickQueued are the only fields the login thread touches, and each is thread-safe.
public class RSS_SpawnPool {

    // How long the pool pauses after maxTries failed attempts in a row, in ticks (600 ticks is 30 seconds)
    // S4: fixed by the plan. The pause keeps a world with no valid spot (a tiny border, no safe biome, a crowded border) from generating chunks forever.
    private static final long pauseTicks = 600L;

    // The longest a waiting take sleeps before it looks at the running and paused flags again, in milliseconds
    // S4: a plain poll(remaining) would keep a waiting login asleep for its whole wait even when the pool pauses a moment later. Waking every 50 ms lets a waiter give up as soon as the pause starts.
    private static final long sliceMs = 50L;

    // What one finished attempt reports back to endAttempt (a miss counts toward the pause, a hit resets that count)
    // S4: resultHanded is only used inside afterCentre, when the walk-out check (phase two) takes over the attempt and its chunk tickets.
    private static final int resultMiss = 0;
    private static final int resultHit = 1;
    private static final int resultHanded = 2;

    private final RandomServerSpawn plugin;
    private final RSS_SpawnFunctions fn;

    // Where the pool reads the current world border from (RSS_BorderGuard::snap)
    // S4: a Supplier instead of a guard reference, so the pool and the guard never need each other at construction time. RSS_BorderGuard.attach finishes the link afterwards.
    private final Supplier<RSS_SpawnFunctions.BorderSnap> snapSource;

    // The ready spawns. A LinkedBlockingQueue is thread-safe, and SpawnPos is an immutable record, so entries can be handed across threads freely.
    private final LinkedBlockingQueue<RSS_SpawnFunctions.SpawnPos> queue = new LinkedBlockingQueue<>();

    // True between start() and stop(). Read by the login thread (take), written on the main thread.
    private volatile boolean running;

    // True while the pool is pausing after too many misses. Read by the login thread so an empty pool answers at once instead of making a player wait for nothing.
    private volatile boolean paused;

    // True while a "top the pool up" task is already queued for the main thread, so a burst of takes queues only one
    private final AtomicBoolean kickQueued = new AtomicBoolean(false);

    // Main thread only: true while one attempt is in flight. Only one attempt runs at a time, which is also what keeps this plugin down to one chunk ticket per chunk.
    private boolean inFlight;

    // Main thread only: failed attempts in a row since the last hit or pause
    private int missCount;

    // Main thread only: the task that ends the current pause, kept so stop() can cancel it
    private BukkitTask pauseTask;

    // Main thread only: every chunk this pool holds a plugin ticket on right now. releaseAll removes them all, and stop() calls it, so a ticket can never leak.
    private final List<Chunk> heldChunks = new ArrayList<>();

    // Main thread only: per ground biome, {exit checks made, exit checks that rejected}. The pool logs it every 100 checks so the owner can see the real rejection rate.
    private final Map<Biome, int[]> exitStats = new LinkedHashMap<>();

    // Main thread only: how many exit checks have run in total
    private int exitChecks;

    public RSS_SpawnPool(RandomServerSpawn plugin, RSS_SpawnFunctions fn, Supplier<RSS_SpawnFunctions.BorderSnap> snap) {
        this.plugin = plugin;
        this.fn = fn;
        this.snapSource = snap;
    }

    // Starts filling the pool. Main thread, from onEnable, after the border guard has taken its first snapshot (the refill reads that snapshot straight away).
    public void start() {
        running = true;
        paused = false;
        refill();
    }

    // Stops the pool for good. Main thread, from onDisable.
    // S4: it removes every chunk ticket the pool still holds (an attempt in flight would otherwise never reach its cleanup), cancels the pause task and empties the queue. The flag goes first, so a late chunk callback does nothing, and a waiting take gives up within one slice.
    public void stop() {
        running = false;
        if (pauseTask != null) {
            pauseTask.cancel();
            pauseTask = null;
        }
        releaseAll();
        queue.clear();
    }

    // Takes one ready spawn, waiting up to waitMs for one. Returns null when none arrives in time, when the pool is paused with nothing in it, or when the pool is stopped.
    // S4: new. NEVER call it on the main thread for a wait: a main-thread call only polls (waiting would freeze the server), so it can return null even though a spawn is a tick away.
    // S4: the login thread calls this OUTSIDE the registration lock (see RSS_SpawnFunctions.assignSpawn), so a slow wait never holds back other logins.
    // S4: a pooled spawn is tested against the current border snapshot before it is handed out (ints only, no world API), so a spawn that was found just before the border shrank is never given to a player.
    // S4: during a pause an empty pool returns null at once, because nothing is being generated and waiting would only stall the login for nothing.
    public RSS_SpawnFunctions.SpawnPos take(long waitMs) {
        final boolean onMain = Bukkit.isPrimaryThread();
        final long endNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, waitMs));
        try {
            while (true) {
                RSS_SpawnFunctions.SpawnPos got = queue.poll();
                if (got == null) {
                    if (!running || paused || onMain)
                        return null;

                    // The pool is empty, so make sure a refill is queued, then sleep for one slice. A refill can finish while no kick is queued (for example right after a pause), so the kick is repeated every slice.
                    kick();
                    final long leftNs = endNs - System.nanoTime();
                    if (leftNs <= 0)
                        return null;
                    got = queue.poll(Math.min(leftNs, TimeUnit.MILLISECONDS.toNanos(sliceMs)), TimeUnit.NANOSECONDS);
                    if (got == null)
                        continue;
                }

                // The pool is below its target now, so ask for a refill.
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

    // Puts an unused candidate back, for example when its player was registered by another thread first
    // S4: new. Any thread. It is only stored when the pool is running and the spawn is still inside the border, and never twice.
    public void giveBack(RSS_SpawnFunctions.SpawnPos p) {
        if (p == null || !running || !inside(p))
            return;
        if (!queue.contains(p))
            queue.offer(p);
    }

    // Takes one ready spawn without ever waiting. Any thread, including the main thread.
    // B12: new (plan Task 16). The respawn handler and the rescue run on the main thread, where take() may not wait (waiting would freeze the server), so they need a plain non-blocking read. Like take() it drops a pooled spawn that is outside the current border and looks at the next one, and it asks for a refill because the pool is below its target now. It returns null when nothing usable is ready. It needs no backoff case because it never waits.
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

    // Looks at a ready spawn that is inside the given border snapshot, without taking it out of the pool. Any thread.
    // B12: new. The rescue uses it as a temporary landing (tier 3 of R1). The spot stays in the pool on purpose: a landing is not a registration, so the same spot can still become a saved spawn later (the re-roll worker takes it with take). The rescue must never ticket chunks (the pool owns the one-ticket-per-chunk rule), and this method touches no chunk. The queue's iterator is weakly consistent, so it is safe while the refill adds spots.
    public RSS_SpawnFunctions.SpawnPos peekInside(RSS_SpawnFunctions.BorderSnap s) {
        for (RSS_SpawnFunctions.SpawnPos p : queue) {
            if (s.blocks().contains(p.x(), p.z()))
                return p;
        }
        return null;
    }

    // Drops pooled spawns that are outside the current border and wakes the refill. Main thread, called by the border guard whenever it publishes a snapshot.
    // S4: new. This is the first of two layers (take is the second) that keep a shrunk border from handing out an old spawn.
    public void onBoundsChanged() {
        final RSS_SpawnFunctions.BorderSnap now = snapSource.get();
        queue.removeIf(p -> !now.blocks().contains(p.x(), p.z()));
        refill();
    }

    // Asks the main thread to top the pool up. Any thread.
    // S4: new. Only one task is ever queued at a time. If the plugin was disabled meanwhile, the scheduler throws and the request is dropped.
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

    // Starts one attempt if the pool is running, not paused, has no attempt in flight, and is below its target. Main thread.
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

    // Phase one, step one: pick a random column inside the border and ask for its chunk. Main thread.
    private void startAttempt() {
        final RSS_SpawnFunctions.BorderSnap now = snapSource.get();
        final int[] col = fn.randomColumn(now.blocks());

        // An empty border box (a tiny or fractional border) has no column to pick: count a miss and let the pause logic handle it.
        if (col == null) {
            endAttempt(false);
            return;
        }

        final int bx = col[0];
        final int bz = col[1];
        final CompletableFuture<Chunk> load = serverWorld.getChunkAtAsync(bx >> 4, bz >> 4);

        // Which thread completes the future is a real-server check, so the callback hops to the main thread unless it is already there.
        load.whenComplete((chunk, err) -> onMain(() -> afterCentre(chunk, err, bx, bz)));
    }

    // Phase one, step two: the centre chunk is loaded, so check the column. Main thread.
    // S4: the chunk is ticketed FIRST so it cannot unload between the async load and the checks, which would turn a world read into a surprise synchronous chunk load. Every ticket is removed by releaseAll before the next attempt starts, on every path (hit, miss, exception), unless phase two took over.
    // S4: the try/catch is not decoration. This runs inside a CompletableFuture callback, which swallows exceptions silently, so an uncaught one would leave inFlight set and freeze the pool forever.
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

    // Phase two, step one: request the other chunks the walk-out check reads. Main thread. The centre chunk is already loaded and ticketed.
    // S4: exitChunks puts the centre first, so index 0 is skipped. For protection.radius 16 that is 4 extra chunks.
    private void startPhaseTwo(RSS_SpawnFunctions.SpawnPos cand) {
        final List<int[]> plus = fn.exitChunks(cand);
        final List<CompletableFuture<Chunk>> loads = new ArrayList<>();
        for (int i = 1; i < plus.size(); i++)
            loads.add(serverWorld.getChunkAtAsync(plus.get(i)[0], plus.get(i)[1]));

        CompletableFuture.allOf(loads.toArray(new CompletableFuture<?>[0])).whenComplete((v, err) -> onMain(() -> afterExit(cand, loads, err)));
    }

    // Phase two, step two: every chunk of the plus is loaded (or one failed). Ticket them, run the walk-out check, offer the spawn if it passes. Main thread.
    // S4: tickets of all five chunks are removed in the finally, before endAttempt starts the next attempt, so the one-ticket-per-chunk rule holds. A failed load is a plain miss.
    private void afterExit(RSS_SpawnFunctions.SpawnPos cand, List<CompletableFuture<Chunk>> loads, Throwable err) {
        if (!running)
            return;

        boolean hit = false;
        try {
            if (err == null) {
                for (CompletableFuture<Chunk> f : loads)
                    hold(f.join());

                // The biome is read only for the statistics, the chunk is ticketed so this cannot load anything.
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

    // Adds a spawn to the pool if it still fits. Returns true when the attempt counts as a hit.
    // S4: a spawn found while the pool was filled by giveBack in the meantime is not stored but still counts as a hit (the search worked), and a spawn already in the pool counts as a miss (nothing new was found).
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

    // True when the spawn's column is inside the current border snapshot (ints only, no world API, safe on any thread)
    private boolean inside(RSS_SpawnFunctions.SpawnPos p) {
        return snapSource.get().blocks().contains(p.x(), p.z());
    }

    // Ends the current attempt and schedules the next one, or pauses after maxTries misses in a row. Main thread.
    // S4: the next attempt is queued for the next tick instead of called directly, so a run of instant misses cannot recurse and every attempt gets its own tick.
    private void endAttempt(boolean hit) {
        inFlight = false;
        if (!running)
            return;

        if (hit)
            missCount = 0;
        else if (++missCount >= maxTries) {
            pause();
            return;
        }

        if (queue.size() >= poolSize)
            return;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> refill());
        } catch (RuntimeException e) {
            // The plugin was disabled meanwhile, nothing more to do.
        }
    }

    // Pauses the refill for pauseTicks and logs why. Main thread.
    // S4: replaces the "found no free safe spawn after N attempts" warning that findSpawn used to log. A player who is asked for a spawn while the pool is paused and empty gets null at once (see take).
    private void pause() {
        paused = true;
        missCount = 0;
        plugin.getLogger().warning("RandomServerSpawn made " + maxTries + " attempts in a row without finding a free safe spawn inside the world border, so the spawn pool is pausing for 30 seconds. While it is paused, a new player gets the default spawn for that session and nothing is saved, and a returning player stays where they logged out. Their next join tries again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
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

    // Runs a task on the main thread: directly when already there, otherwise through the scheduler. Does nothing when the pool is stopped.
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
            // The plugin was disabled meanwhile. stop() already removed the tickets, so dropping the task is safe.
        }
    }

    // Takes a plugin chunk ticket and remembers it so releaseAll can remove it
    // S4: only a ticket that was really added is remembered (addPluginChunkTicket returns false when the plugin already has one on that chunk), so releaseAll never removes a ticket this pool does not own.
    private void hold(Chunk c) {
        if (c.addPluginChunkTicket(plugin))
            heldChunks.add(c);
    }

    // Removes every ticket this pool holds
    // S4: the list is cleared before the loop ends, and each remove is isolated, so one failing remove cannot leave the rest behind.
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
    // S4: the plan asks for one INFO line per 100 exit checks (rejected of checked, by biome), so the owner can see which biome starves the pool and widen spawn.rayExemptBiomes.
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

    // The registry name of a biome for the log, for example minecraft:plains
    // S4: new. This is the only place the pool reads a biome's name, so if the registry call differs on Paper 26.2 only this method needs changing (real-server check). It falls back to the object's own text.
    private static String biomeName(Biome b) {
        final NamespacedKey key = Registry.BIOME.getKey(b);
        return key == null ? String.valueOf(b) : key.toString();
    }

    // Logs an unexpected exception from the refill chain with its stack trace
    private void complain(Throwable t) {
        plugin.getLogger().log(Level.SEVERE, "RandomServerSpawn's spawn pool hit an unexpected error while checking a spawn. The attempt counts as a miss and the pool keeps running.", t);
    }
}
