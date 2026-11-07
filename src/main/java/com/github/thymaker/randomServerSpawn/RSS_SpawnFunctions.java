package com.github.thymaker.randomServerSpawn;

import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnFunctions {

    // The text a player sees when a random spawn was applied to them
    public static final String msgSpawn = "You have been spawned at a random location. You will spawn here by default when you do not have a bed or respawn anchor.";

    // The text a player sees when they were moved back inside the world border
    public static final String msgBorder = "The world border changed, so you were moved back inside it.";

    // The exit check proves a player can walk out of the protected zone around a spawn
    private static final int exitStepUp = 1;

    // The largest drop DOWN between two neighboring columns. Three blocks is the most a player can fall without taking damage.
    private static final int exitDropMax = 3;

    // Top blocks a walker may not step onto, because they hurt or kill
    private static final Set<Material> exitBlockedTops = Collections.unmodifiableSet(EnumSet.of(Material.LAVA, Material.MAGMA_BLOCK, Material.CACTUS));

    // The four straight lines as {dx, dz}: north (z - 1), east (x + 1), south (z + 1), west (x - 1), in that fixed order
    private static final int[][] exitDirs = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};

    // The one registration lock: every write to spawnMap for a player who does not have an entry yet happens while holding it
    private final Object lock = new Object();

    // Reads the live world border and snapshots it
    public BorderSnap liveBorder() {
        final WorldBorder border = serverWorld.getWorldBorder();
        final Location center = border.getCenter();
        return BorderSnap.of(center.getX(), center.getZ(), border.getSize(), border.getMaxCenterCoordinate());
    }

    // Picks a random block column uniform over the whole blocks inside the box, as ints only
    public int[] randomColumn(Bounds b) {
        if (b.isEmpty())
            return null;

        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        return new int[]{(int) rng.nextLong(b.minX(), (long) b.maxX() + 1), (int) rng.nextLong(b.minZ(), (long) b.maxZ() + 1)};
    }

    // Checks one block column and returns the spawn for it, or null if the column is not safe
    public SpawnPos checkColumn(int bx, int bz) {
        final int groundY = serverWorld.getHighestBlockYAt(bx, bz, HeightMap.MOTION_BLOCKING);

        if (groundY < minHeight)
            return null;

        // The ground block must be one of the safe blocks
        final Block groundBlock = serverWorld.getBlockAt(bx, groundY, bz);
        if (!safeBlocks.contains(groundBlock.getType()))
            return null;

        // The biome is read at the ground block
        final Biome groundBiome = serverWorld.getBiome(bx, groundY, bz);
        if (!safeBiomes.contains(groundBiome))
            return null;

        // The two cells the player occupies are ground + 1 (feet) and ground + 2 (head)
        if (!isBodyClear(serverWorld.getBlockAt(bx, groundY + 1, bz)) || !isBodyClear(serverWorld.getBlockAt(bx, groundY + 2, bz)))
            return null;

        return new SpawnPos(bx, groundY, bz);
    }

    // True when a player can stand in this cell: passable, not a liquid, and not on the deny list
    private boolean isBodyClear(Block cell) {
        return cell.isPassable() && !cell.isLiquid() && !unsafeBlocks.contains(cell.getType());
    }

    // Returns true when the candidate is far enough from every saved spawn, ignoring the spawn of one player if excludeId is given
    public boolean isFreeSpot(SpawnPos p, UUID excludeId) {
        final int gap = minGap;
        final int radius = protRadius;
        for (RSS_DatabaseManager.PlayerData taken : spawnMap.values()) {
            if (taken.id().equals(excludeId))
                continue;

            final int dx = Math.abs(p.x() - taken.x());
            final int dz = Math.abs(p.z() - taken.z());

            if (dx < gap && dz < gap)
                return false;

            if (dx < radius && Math.abs(p.y() - taken.y()) < radius && dz < radius)
                return false;
        }
        return true;
    }

    // True when the block at bx, by, and bz in world w lies inside the protected zone of any saved spawn
    public boolean isProtected(World w, int bx, int by, int bz) {
        if (w != serverWorld)
            return false;

        final int radius = protRadius;
        for (RSS_DatabaseManager.PlayerData zone : spawnMap.values()) {
            if (Math.abs(bx - zone.x()) < radius && Math.abs(by - zone.y()) < radius && Math.abs(bz - zone.z()) < radius)
                return true;
        }
        return false;
    }

    // Builds the Location a player is placed at for a saved spawn: on first join, on every respawn without a bed or anchor, and after a restart
    public Location toLocation(RSS_DatabaseManager.PlayerData d) {
        return new Location(serverWorld, d.x() + 0.5, d.y() + 1, d.z() + 0.5);
    }

    // Where a player was put by the border fallback, and which step of the fallback order put them there

    // Returns the Location a player respawns at for their saved spawn, after checking that the saved spot is still usable
    public Location safeRespawn(RSS_DatabaseManager.PlayerData d) {
        // The ground block first, then the feet cell, then the head cell
        final boolean intact = safeBlocks.contains(serverWorld.getBlockAt(d.x(), d.y(), d.z()).getType())
                && isBodyClear(serverWorld.getBlockAt(d.x(), d.y() + 1, d.z()))
                && isBodyClear(serverWorld.getBlockAt(d.x(), d.y() + 2, d.z()));
        if (intact)
            return toLocation(d);

        // Not intact: find the top of the same column.
        final int topY = serverWorld.getHighestBlockYAt(d.x(), d.z(), HeightMap.MOTION_BLOCKING);

        // An empty column reads as one below the world's minimum height, so keep the saved spot instead of standing in the void.
        if (topY < serverWorld.getMinHeight())
            return toLocation(d);

        // Stand on top of the highest block, centered like toLocation, in the same world.
        return new Location(serverWorld, d.x() + 0.5, topY + 1, d.z() + 0.5);
    }

    // The temporary landing for a player who cannot be placed at a random spawn that is inside the world border
    public Landing borderFallback(Location target) {
        if (target == null || target.getWorld() != serverWorld)
            return null;
        if (!borderGuard.snap().outside(target.getX(), target.getZ()))
            return null;

        // The world spawn, centred on its block, when it is inside the border
        final RSS_BorderGuard.PointD spot = borderGuard.spawnLanding();
        if (spot != null)
            return new Landing(new Location(serverWorld, spot.x(), spot.y(), spot.z()), false);

        // The world spawn is outside the border, so the surface at the world origin is the last resort
        final RSS_BorderGuard.PointD origin = borderGuard.originLanding();
        if (origin == null)
            return null;
        return new Landing(new Location(serverWorld, origin.x(), origin.y(), origin.z()), true);
    }

    // True when the exit check applies to this spawn,
    public boolean needsExitCheck(SpawnPos p) {
        return !rayExemptBiomes.contains(serverWorld.getBiome(p.x(), p.y(), p.z()));
    }

    // The chunks the four lines read, as {chunkX, chunkZ}, the spawn's own chunk first. A plus shape: the chunk row and the chunk column through the spawn, out to protRadius blocks each way.
    public List<int[]> exitChunks(SpawnPos p) {
        final int reach = protRadius;
        final int cx = p.x() >> 4;
        final int cz = p.z() >> 4;
        final int xLow = (p.x() - reach) >> 4;
        final int xHigh = (p.x() + reach) >> 4;
        final int zLow = (p.z() - reach) >> 4;
        final int zHigh = (p.z() + reach) >> 4;

        final List<int[]> plus = new ArrayList<>();
        plus.add(new int[]{cx, cz});
        for (int x = xLow; x <= xHigh; x++) {
            if (x != cx)
                plus.add(new int[]{x, cz});
        }
        for (int z = zLow; z <= zHigh; z++) {
            if (z != cz)
                plus.add(new int[]{cx, z});
        }
        return plus;
    }

    // Runs the exit check and every chunk from exitChunks must already be loaded and ticketed.
    public boolean checkExit(SpawnPos p) {
        for (int[] c : exitChunks(p)) {
            if (!serverWorld.isChunkLoaded(c[0], c[1]))
                return false;
        }

        final int reach = protRadius;
        for (int[] dir : exitDirs) {
            if (lineWalkable(p, dir[0], dir[1], reach))
                return true;
        }
        return false;
    }

    // Walks one straight line of `reach` steps away from the spawn and says whether every step is walkable
    private boolean lineWalkable(SpawnPos p, int dx, int dz, int reach) {
        int prevY = p.y();
        for (int step = 1; step <= reach; step++) {
            final int wx = p.x() + dx * step;
            final int wz = p.z() + dz * step;
            final int topY = serverWorld.getHighestBlockYAt(wx, wz, HeightMap.MOTION_BLOCKING_NO_LEAVES);

            if (topY - prevY > exitStepUp || prevY - topY > exitDropMax)
                return false;
            if (exitBlockedTops.contains(serverWorld.getBlockAt(wx, topY, wz).getType()))
                return false;

            prevY = topY;
        }
        return true;
    }

    // Registers a pooled candidate for a player, if the player still has no spawn and the candidate is still valid
    public RSS_DatabaseManager.PlayerData tryRegister(UUID id, SpawnPos cand) {
        synchronized (lock) {
            final RSS_DatabaseManager.PlayerData existing = spawnMap.get(id);
            if (existing != null && !borderGuard.isStale(existing))
                return existing;

            if (!borderGuard.snap().blocks().contains(cand.x(), cand.z()))
                return null;
            if (!isFreeSpot(cand, id))
                return null;

            final RSS_DatabaseManager.PlayerData fresh = new RSS_DatabaseManager.PlayerData(id, cand.x(), cand.y(), cand.z());

            if (existing == null) {
                final RSS_DatabaseManager.PlayerData prior = spawnMap.putIfAbsent(id, fresh);
                if (prior != null)
                    return prior;
            } else if (!spawnMap.replace(id, existing, fresh)) {
                return spawnMap.get(id);
            }

            databaseManager.queueInsert(fresh);
            return fresh;
        }
    }

    // Returns the player's saved spawn, or takes a ready one from the pool, registers it in memory and queues it to be saved. Returns the existing entry untouched if there already is one, and null when no spawn could be given in time.
    public RSS_DatabaseManager.PlayerData tryAssign(UUID id, long waitMs) {
        // Lock-free fast path: a player who already has a spawn never touches the pool.
        final RSS_DatabaseManager.PlayerData known = spawnMap.get(id);
        if (known != null && !borderGuard.isStale(known))
            return known;

        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, waitMs));
        boolean tried = false;
        while (true) {
            final long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            // The first pass always asks the pool once (waitMs 0 means a plain poll), later passes stop at the deadline.
            if (tried && leftMs <= 0)
                break;

            final SpawnPos cand = spawnPool.take(Math.max(0L, leftMs));
            tried = true;
            if (cand == null)
                break;

            final RSS_DatabaseManager.PlayerData result = tryRegister(id, cand);
            if (result == null)
                continue;

            // The entry is ours when it holds the candidate's own spot. Otherwise, another thread registered this player first, so the candidate is unused.
            if (result.x() == cand.x() && result.y() == cand.y() && result.z() == cand.z())
                return result;

            spawnPool.giveBack(cand);
            return result;
        }

        return null;
    }

    // Returns the player's valid saved spawn, or gets one from the pool, and logs a warning when none could be given in time
    public RSS_DatabaseManager.PlayerData assignSpawn(UUID id, long waitMs) {
        final RSS_DatabaseManager.PlayerData got = tryAssign(id, waitMs);
        if (got != null)
            return got;

        databaseManager.logger.warning("RandomServerSpawn could not give player " + id + " a random spawn within " + waitMs + " ms because the spawn pool had no free safe spot ready, so nothing was saved. A new player gets the default spawn for this session and a returning player stays where they logged out. Their next join tries again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
        return null;
    }

    // The result of a spawn search: the whole block (ints) the search ended on
    public record SpawnPos(int x, int y, int z) {
    }

    // The whole blocks that lie completely inside the world border, as an inclusive box of block coordinates
    public record Bounds(int minX, int maxX, int minZ, int maxZ) {
        // True when the block column is one of the blocks in this box
        public boolean contains(int bx, int bz) {
            return bx >= minX && bx <= maxX && bz >= minZ && bz <= maxZ;
        }

        // True when the box holds no block at all,
        public boolean isEmpty() {
            return minX > maxX || minZ > maxZ;
        }
    }

    // An immutable snapshot of the world border
    public record BorderSnap(double minX, double maxX, double minZ, double maxZ, Bounds blocks) {
        // Builds a snapshot from the border center, the border size and the game's absolute center limit
        public static BorderSnap of(double cx, double cz, double size, double maxCenter) {
            final double half = size / 2;

            final double minX = Math.max(cx - half, -maxCenter);
            final double maxX = Math.min(cx + half, maxCenter);
            final double minZ = Math.max(cz - half, -maxCenter);
            final double maxZ = Math.min(cz + half, maxCenter);

            final Bounds blocks = new Bounds((int) Math.ceil(minX), (int) Math.floor(maxX) - 1, (int) Math.ceil(minZ), (int) Math.floor(maxZ) - 1);
            return new BorderSnap(minX, maxX, minZ, maxZ, blocks);
        }

        // True when the point is outside the border
        public boolean outside(double x, double z) {
            return !(x >= minX && x < maxX && z >= minZ && z < maxZ);
        }
    }

    public record Landing(Location where, boolean atOrigin) {
    }
}
