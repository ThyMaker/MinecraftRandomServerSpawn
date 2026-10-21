package com.github.thymaker.randomServerSpawn;

// S2: the org.bukkit.Bukkit and org.bukkit.plugin.java.JavaPlugin imports are removed. Their only use was the async scheduler call in assignSpawn, which now goes through databaseManager.queueInsert.
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;

import java.util.UUID;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnFunctions {

    // The result of a spawn search: the whole block (ints) the search ended on
    // B3: new record (bug #3). A search used to leave its answer in the shared statics x, y and z, where any other search could overwrite it before the caller read it. It now returns the answer instead. The ints are the Math.floor of the final doubles, the same flooring PlayerData.floored did in B2, so the saved block, the db row and the spawn Location are exactly what they were. A record is immutable, so it is safe to hand between threads.
    public record SpawnPos(int x, int y, int z) {}

    // The text a player sees when a random spawn was applied to them (the SPAWN text of decision D7, verbatim)
    // B4: one shared constant, so the listener never repeats a text literal and B12 can add msgBorder (the BORDER text) next to it. Fixes the typo the old literal had ("Your have been spawned", bug #22).
    public static final String msgSpawn = "You have been spawned at a random location. You will spawn here by default when you do not have a bed or respawn anchor.";

    // The one registration lock: every write to spawnMap for a player who does not have an entry yet happens while holding it
    // B4: without it, two different new players (or two events for one UUID) could each run a search against the same stale map and each register a spawn (bugs #2 and #20). Holding it across the check, the search and the write makes "does this player have a spawn? if not, find and register one" a single step.
    // B4: it is private on purpose. The only way in is assignSpawn, so nothing can write spawnMap for a new player without taking it.
    private final Object lock = new Object();

    // Generates random x and z coordinates within the world border
    // B3: returns {x, z} instead of writing the shared statics x and z (bug #3), so each search owns its coordinates. The name and the formula are unchanged on purpose: B5 renames it and replaces the generator.
    public double[] generateXYSpawnCoords() {
        double newX = worldMinX + Math.random() * ((worldMaxX - worldMinX) + 1);
        double newZ = worldMinZ + Math.random() * ((worldMaxZ - worldMinZ) + 1);
        return new double[]{newX, newZ};
    }

    // Checks all blocks at the X and Z coords if they are safe to spawn, saving the highest possible block at the Y axis
    // B3: x, y and z are local variables now and the answer is returned as a SpawnPos (bug #3), so two searches can never read each other's coordinates. It also draws its own first x and z: the join handler used to call generateXYSpawnCoords() just before this method, and that call is gone, but the draws are the same two in the same order (x then z), so seeded results are identical.
    // B3: the loop below is deliberately untouched, so the known search bugs (#8 no attempt cap, #9 the overlap check never rejects, #10 y is one too high, #11 truncation on negative coordinates) behave exactly as before until B5 and B6 fix them. This chunk only moves state.
    public SpawnPos findOriginSpawn() {
        // Variables for determining spawn
        boolean safeBlockFound = false;
        double[] startCoords = generateXYSpawnCoords();
        double x = startCoords[0];
        double z = startCoords[1];
        double y = 63;
        double prevSafeYCoord = Integer.MIN_VALUE;

        do {
            if (isSafeBlock(x, y, z) && isSafeBiome(x, y, z) && y > prevSafeYCoord) {
                if (checkForAir(x, y, z)) {
                    prevSafeYCoord = y;

                    if (isNotExistingSpawn(x, y, z))
                        safeBlockFound = true;
                }
            }
            if (!safeBlockFound && y > 255) {
                y = 63;
                prevSafeYCoord = Integer.MIN_VALUE;

                // B3: both new coordinates come from one call, the same two draws in the same order as before.
                double[] newCoords = generateXYSpawnCoords();
                x = newCoords[0];
                z = newCoords[1];
            } else if (y < 256)
                y++;
        } while (!safeBlockFound && prevSafeYCoord == Integer.MIN_VALUE);

        // B3: floor (not truncate) once here, where the doubles become the block ints that are saved and spawned at, so the db row and the memory entry can never differ (bug #12, closed in B2). For negative coordinates (int) would round toward zero, so -10.5 would become -10 while the player stands in block -11.
        return new SpawnPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }

    // Takes in a list of determined safe blocks and a block to compare to and returns true or false if they are the same
    // B3: the coordinates are arguments and the block read is a local variable instead of the shared statics x, y, z and foundBlock (bug #3). The (int) casts are unchanged on purpose (bug #11 is fixed in B5).
    public boolean isSafeBlock(double x, double y, double z) {

        Material foundBlock = serverWorld.getType((int) x, (int) y, (int) z);

        boolean isWaterLogged = false;
        Block foundBlockData = serverWorld.getBlockAt((int) x, (int) y, (int) z);

        if (foundBlockData.getBlockData() instanceof Waterlogged) {
            isWaterLogged = ((Waterlogged) foundBlockData.getBlockData()).isWaterlogged();
        }

        for (Material safeBlock : safeBlocks)
            if (foundBlock == safeBlock && !isWaterLogged)
                return true;

        return false;
    }

    // Takes in a list of determined safe biomes and a block's biome to compare to and returns true or false if they are the same
    // B3: the coordinates are arguments and the biome read is a local variable instead of the shared statics x, y, z and foundBiome (bug #3). The (int) casts are unchanged on purpose (bug #11 is fixed in B5).
    public boolean isSafeBiome(double x, double y, double z) {

        Biome foundBiome = serverWorld.getBiome((int) x, (int) y, (int) z);

        for (Biome safeBiome : safeBiomes)
            if (foundBiome == safeBiome)
                return true;

        return false;
    }

    // Returns true or false if the blocks above the coordinate are "safe" or not
    // B3: takes the coordinates as arguments and builds its two Locations as local variables instead of calling set() on the shared safeBlockLocation, safeBlockLocationPlueOne and safeBlockLocationPlueTwo (bug #3). Those shared objects were mutated by every search, so one search could change the Location another was about to read. getBlockAt(Location) floors the coordinates exactly as before, so the blocks checked are the same two (y+1 and y+2). The unused base Location (safeBlockLocation) was only ever set here and is gone.
    public boolean checkForAir(double x, double y, double z) {
        Location aboveOne = new Location(serverWorld, x, y + 1, z);
        Location aboveTwo = new Location(serverWorld, x, y + 2, z);

        return serverWorld.getBlockAt(aboveOne).getType() == Material.AIR && serverWorld.getBlockAt(aboveTwo).getType() == Material.AIR;
    }

    // Returns true or false if spawn that was found exists to another player or not
    // B3: the candidate coordinates are arguments instead of the shared statics x, y and z (bug #3). The comparison itself is unchanged (the overlap check still never rejects, bug #9, fixed in B6).
    public boolean isNotExistingSpawn(double x, double y, double z) {
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list. This runs on the async login thread while other threads add entries, which a fail-fast ArrayList iterator could not survive. x(), y() and z() are the record accessors of the saved block.
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());
            Location blockLocation = new Location(serverWorld, x, y, z);

            int spawnProtectionRadius = 16;

            if (blockLocation.getWorld() != spawnLocation.getWorld())
                continue;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius)
                return false;

        }
        return true;
    }

    // Builds the Location a player is placed at for a saved spawn: on first join, on every respawn without a bed or anchor, and after a restart
    // B2: one shared builder, so a spawn is the same block centre everywhere. x and z get +0.5 because the saved ints are block corners, and a player standing on a corner overlaps two columns. y is the saved y plus 1, exactly as the old call sites computed it (the meaning of the saved y changes in B5, not here).
    // B2: it returns a new Location on every call, so nothing else holds a reference that another thread could change with set().
    public Location toLocation(RSS_DatabaseManager.PlayerData d) {
        return new Location(serverWorld, d.x() + 0.5, d.y() + 1, d.z() + 0.5);
    }

    // Returns the player's saved spawn, or finds a new one, registers it in memory and queues it to be saved. Returns the existing entry untouched if there already is one.
    // B4: new (bugs #2, #20, D3). Registration order is: memory first, then the database, so a second event for the same UUID in the window before the insert finishes already finds the entry and does not search again. The old code wrote memory only after the insert.
    // B4: the check, the search and putIfAbsent all run while holding the lock, so two different new players are searched one after the other, and exactly one registration and one persist call happen per UUID.
    // B4: interim limits that later tasks remove. The search runs on the login thread inside the lock (S4 moves world work to the main thread and the lock then only guards the registration). findOriginSpawn still has no attempt cap (B6), so a world with no safe spot still hangs the search, and with the lock now holds back other new players too.
    // B4: never call this with a null id (the join handler returns before it) and never from the main thread, because the search can take long.
    public RSS_DatabaseManager.PlayerData assignSpawn(UUID id) {
        synchronized (lock) {
            // Another thread may have registered this player while this one waited for the lock, so check again inside it.
            final RSS_DatabaseManager.PlayerData existing = spawnMap.get(id);
            if (existing != null)
                return existing;

            // One search, locals only (B3), returned as whole blocks.
            final SpawnPos foundPos = findOriginSpawn();
            final RSS_DatabaseManager.PlayerData fresh = new RSS_DatabaseManager.PlayerData(id, foundPos.x(), foundPos.y(), foundPos.z());

            // Memory first. putIfAbsent never overwrites, so even if something wrote the entry without taking the lock, the existing entry wins and nothing is persisted twice.
            final RSS_DatabaseManager.PlayerData prior = spawnMap.putIfAbsent(id, fresh);
            if (prior != null)
                return prior;

            // Then persist, through the plugin's own writer thread (JDBC stays off the main and the login thread). It carries its own entry (B3).
            // S2: replaces the Bukkit async task (V2). Bukkit ran saves on an unordered pool and cancelled pending ones at disable. queueInsert queues the save on the single RSS-DB thread, in the order it was called, and never blocks.
            // S2: ordering rule, for this method and for every later writer of spawnMap (tryRegister in S4, the re-roll worker and respawn path in B12): the map write and queueInsert stay inside the SAME lock hold. Two registrations for one UUID could otherwise reach the queue in the opposite order from the map, and the database would keep the older spawn. queueInsert never blocks, so calling it while holding the lock is safe.
            // S2: the plugin no longer has to be looked up with JavaPlugin.getPlugin here (B4 needed that for the scheduler), because the database manager owns its writer.
            databaseManager.queueInsert(fresh);
            return fresh;
        }
    }
}
