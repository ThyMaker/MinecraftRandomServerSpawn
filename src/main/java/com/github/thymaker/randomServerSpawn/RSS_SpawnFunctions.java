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

    // F3: how far from the saved column the nearby search for a safe standing spot looks, in blocks. The search never goes farther than protRadius - 1, so it stays inside the protected zone.
    private static final int standReach = 4;

    // F3: every column offset {dx, dz} within standReach of the saved column (the saved column itself excluded), nearest first. Ties are broken by the smaller dz, then the smaller dx, so the order is fixed and a test can pin it down. It has 48 entries at standReach 4.
    private static final int[][] standRing = buildStandRing();

    // The one registration lock: every write to spawnMap for a player who does not have an entry yet happens while holding it
    private final Object lock = new Object();

    // F3: true once the "no safe spot anywhere" warning of standSpot was logged, so it appears once per server run and not on every respawn. Main thread only, like standSpot.
    private boolean keptWarned;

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

    // F2: true when a location is in the column of a saved spawn: the same world and the same block X and Z. The join check and the rescue check use it to make sure the player is still where this plugin put them before they are nudged to a corrected spot.
    // Why: both checks run some ticks after the first teleport, and another plugin (or the player) may have moved them meanwhile. Nudging someone who is no longer at the saved spot would teleport them away from where they went on their own.
    // getBlockX and getBlockZ floor the coordinate, like the player's own block position does, so a saved spawn at a negative X or Z (block -1 spans -1.0 up to but not including 0.0) still matches a player standing at -0.5. It only reads the Location, so it is safe on any thread, but every caller is on the main thread.
    public boolean isAtColumn(Location at, RSS_DatabaseManager.PlayerData d) {
        return at != null && at.getWorld() == serverWorld && at.getBlockX() == d.x() && at.getBlockZ() == d.z();
    }

    // F3: returns where a player is put for a saved spawn, after checking that the spot can still be stood on. This replaces safeRespawn.
    // Why: safeRespawn stood the player on the highest block of the saved column without looking at what that block was, so lava, magma or a cactus on top put the player in the hazard. Walking down the column is no fix either, because below a lava top the only standable places are caves or a lava lake bed, which brings back the cave softlock the minimum height and the exit check exist to prevent.
    // The chain goes from the cheapest answer to the last resort, and a hazard is local, so a neighbouring column almost always keeps the player inside their own spawn area: (1) the saved spot, (2) the top of the saved column, (3) a small search around the column, (4) the world spawn landing, then the world origin landing, (5) the saved spot anyway.
    // Main thread only. The reads of the saved column may load its chunk synchronously (one respawn or one join check can afford that), but the nearby search never loads a chunk. d must not be stale, because the search assumes the saved column is inside the border.
    public Stand standSpot(RSS_DatabaseManager.PlayerData d) {
        // Step 1, SAVED: the spot is intact when the ground block is still a safe block and the feet and head cells are clear. This is the old safeRespawn test, ground first, then feet, then head, so an intact spot costs at most 3 reads.
        if (safeBlocks.contains(serverWorld.getBlockAt(d.x(), d.y(), d.z()).getType())
                && isBodyClear(serverWorld.getBlockAt(d.x(), d.y() + 1, d.z()))
                && isBodyClear(serverWorld.getBlockAt(d.x(), d.y() + 2, d.z())))
            return new Stand(toLocation(d), StandStep.SAVED);

        // Step 2, COLUMN: stand on the top of the same column when that top is safe. The heightmap skips leaves, so a canopy over the column is ignored and the player stands under it, never on it. An empty column reads as one block below the world, which the minimum-height test turns into a skip.
        final int topY = standTop(d.x(), d.z());
        if (topY >= serverWorld.getMinHeight() && canStand(d.x(), topY, d.z()))
            // When the top is the saved ground block itself (for example the grass turned to dirt) the player does not move, so that case counts as SAVED.
            return new Stand(new Location(serverWorld, d.x() + 0.5, topY + 1, d.z() + 0.5), topY == d.y() ? StandStep.SAVED : StandStep.COLUMN);

        // Step 3, NEARBY: the nearest column around the saved one that can be stood on. The ring is sorted by distance, so the first match is the nearest one and the loop can stop as soon as a column is beyond the reach.
        // Why only loaded chunks: this search must never cause a chunk load, and the player respawns right next to the saved column anyway. Why the exact border test at the block centre: it is the same test that decides a player is outside the border, so a nearby spot is never one that border damage would hit.
        final BorderSnap border = borderGuard.snap();
        final int reach = Math.min(standReach, protRadius - 1);
        for (int[] off : standRing) {
            if (off[0] * off[0] + off[1] * off[1] > reach * reach)
                break;

            final int cx = d.x() + off[0];
            final int cz = d.z() + off[1];
            if (!serverWorld.isChunkLoaded(cx >> 4, cz >> 4))
                continue;
            if (border.outside(cx + 0.5, cz + 0.5))
                continue;

            final int top = standTop(cx, cz);
            if (top >= serverWorld.getMinHeight() && canStand(cx, top, cz))
                return new Stand(new Location(serverWorld, cx + 0.5, top + 1, cz + 0.5), StandStep.NEARBY);
        }

        // Step 4, WORLD_SPAWN or ORIGIN: the existing landings, the world spawn first and the world origin only when the world spawn is outside the border. Both are already centred and tested against the border.
        final RSS_BorderGuard.PointD spot = borderGuard.spawnLanding();
        if (spot != null)
            return new Stand(new Location(serverWorld, spot.x(), spot.y(), spot.z()), StandStep.WORLD_SPAWN);

        final RSS_BorderGuard.PointD origin = borderGuard.originLanding();
        if (origin != null)
            return new Stand(new Location(serverWorld, origin.x(), origin.y(), origin.z()), StandStep.ORIGIN);

        // Step 5, KEPT: nothing is usable, so the player stays at the saved spot. The warning is logged once per server run, because it repeats for every respawn while the cause lasts.
        if (!keptWarned) {
            keptWarned = true;
            databaseManager.logger.warning("RandomServerSpawn found no safe spot at or near the saved spawn (" + d.x() + ", " + d.y() + ", " + d.z() + ") of player " + d.id() + ", and it has no world spawn or world origin landing inside the world border either, so the player is placed at the saved spot anyway. This is logged once per server run. Check that spot for lava, a cactus or other blocks, and make sure the world border contains the world spawn or the world origin (0, 0).");
        }
        return new Stand(toLocation(d), StandStep.KEPT);
    }

    // F3: the top block of a column for the stand checks. MOTION_BLOCKING_NO_LEAVES is used like in the exit check, so leaves over the column never count as the top and a player is never put on a canopy.
    private int standTop(int bx, int bz) {
        return serverWorld.getHighestBlockYAt(bx, bz, HeightMap.MOTION_BLOCKING_NO_LEAVES);
    }

    // F3: true when a player can stand on the block at (bx, topY, bz): the block is solid, not a liquid, not a hurting top block and not on the deny list, and the feet and head cells above it are clear. The ground is read once and then judged, so a rejected column costs 2 reads with the heightmap read.
    private boolean canStand(int bx, int topY, int bz) {
        final Block ground = serverWorld.getBlockAt(bx, topY, bz);
        final Material type = ground.getType();
        if (ground.isPassable() || ground.isLiquid() || exitBlockedTops.contains(type) || unsafeBlocks.contains(type))
            return false;

        return isBodyClear(serverWorld.getBlockAt(bx, topY + 1, bz)) && isBodyClear(serverWorld.getBlockAt(bx, topY + 2, bz));
    }

    // F3: builds standRing once. Every offset inside the circle of radius standReach except the saved column, sorted by squared distance, then dz, then dx.
    private static int[][] buildStandRing() {
        final List<int[]> cells = new ArrayList<>();
        for (int dx = -standReach; dx <= standReach; dx++) {
            for (int dz = -standReach; dz <= standReach; dz++) {
                if ((dx != 0 || dz != 0) && dx * dx + dz * dz <= standReach * standReach)
                    cells.add(new int[]{dx, dz});
            }
        }
        cells.sort(Comparator.comparingInt((int[] c) -> c[0] * c[0] + c[1] * c[1]).thenComparingInt(c -> c[1]).thenComparingInt(c -> c[0]));
        return cells.toArray(new int[0][]);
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

    // Where a player was put by the border fallback, and which step of the fallback order put them there
    public record Landing(Location where, boolean atOrigin) {
    }

    // F3: which step of the standSpot chain produced a position, from the cheapest to the last resort
    public enum StandStep {SAVED, COLUMN, NEARBY, WORLD_SPAWN, ORIGIN, KEPT}

    // F3: where a player is put for a saved spawn, and which step of the chain chose it. A landing (the world spawn or the world origin) is not the player's own spawn area, so callers log it and the join and rescue code (Task 20) treats it differently.
    public record Stand(Location where, StandStep step) {
        // True when the position is a fallback landing and not a spot at or next to the saved spawn
        public boolean isLanding() {
            return step == StandStep.WORLD_SPAWN || step == StandStep.ORIGIN;
        }
    }
}
