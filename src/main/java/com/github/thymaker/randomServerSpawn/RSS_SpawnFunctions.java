package com.github.thymaker.randomServerSpawn;

// S2: the org.bukkit.Bukkit and org.bukkit.plugin.java.JavaPlugin imports are removed. Their only use was the async scheduler call in assignSpawn, which now goes through databaseManager.queueInsert.
// B5: HeightMap (the surface lookup), WorldBorder (the live border read) and ThreadLocalRandom (the column picker) are added. Waterlogged is removed together with the waterlogged check, which could never matter for a grass block.
// B8: the org.bukkit.Material import is removed. Its only use was the safeBlocks loop in checkColumn, which is now a Set lookup.
// S4: Material is back (the exit check's blocked-top set), plus the collections the exit check builds and TimeUnit for the wait deadline in assignSpawn.
// B9: World is added for isProtected, whose first parameter is the world the block is in.
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnFunctions {

    // The result of a spawn search: the whole block (ints) the search ended on
    // B3: new record (bug #3). A search used to leave its answer in the shared statics x, y and z, where any other search could overwrite it before the caller read it. It now returns the answer instead. The ints are the Math.floor of the final doubles, the same flooring PlayerData.floored did in B2, so the saved block, the db row and the spawn Location are exactly what they were. A record is immutable, so it is safe to hand between threads.
    // B5: the line above about flooring no longer applies, because the search now picks whole block ints directly and nothing is floored. The y is now the GROUND block itself (the grass block), not the block above it, and toLocation adds the +1 where the player stands (bug #10). Rows saved before this task hold the old meaning, so the old player.db must be deleted (decision D2).
    public record SpawnPos(int x, int y, int z) {}

    // The whole blocks that lie completely inside the world border, as an inclusive box of block coordinates
    // B5: new (bug #11). Candidates are picked as ints from this box, so the block that is validated is the block the player stands in, and no candidate can lie past the edge (the old random * (range + 1) could land one block over). It is deliberately conservative, a block only partly inside the border is left out, which makes it the right test for choosing spawns and the WRONG test for deciding that a player is outside (see BorderSnap.outside).
    public record Bounds(int minX, int maxX, int minZ, int maxZ) {
        // True when the block column (bx, bz) is one of the blocks in this box
        public boolean contains(int bx, int bz) {
            return bx >= minX && bx <= maxX && bz >= minZ && bz <= maxZ;
        }

        // True when the box holds no block at all, for example a 1 by 1 border centred on a block corner. A search on an empty box must stop at once instead of looping.
        public boolean isEmpty() {
            return minX > maxX || minZ > maxZ;
        }
    }

    // An immutable snapshot of the world border: the exact double box plus the whole-block Bounds derived from it
    // B5: new. It is a record of finals so S4 can hand it between the main thread and the login thread safely. It holds two predicates on purpose: Bounds (conservative, whole blocks) chooses spawns, and outside (exact doubles) decides whether a player is outside, so a player standing in the outer band of a fractional border is never wrongly flagged.
    public record BorderSnap(double minX, double maxX, double minZ, double maxZ, Bounds blocks) {
        // Builds a snapshot from the border centre, the border size and the game's absolute centre limit. Pure math, no Bukkit calls, so it can be tested on its own.
        public static BorderSnap of(double cx, double cz, double size, double maxCenter) {
            final double half = size / 2;
            // The clamp matters for an off-centre border: its naive box can reach past the game's absolute limit (vanilla clamps the same way), and a spawn out there would be past what the game can load.
            final double minX = Math.max(cx - half, -maxCenter);
            final double maxX = Math.min(cx + half, maxCenter);
            final double minZ = Math.max(cz - half, -maxCenter);
            final double maxZ = Math.min(cz + half, maxCenter);
            // A block bx is fully inside when bx >= minX and bx + 1 <= maxX, which is ceil(minX) <= bx <= floor(maxX) - 1.
            final Bounds blocks = new Bounds((int) Math.ceil(minX), (int) Math.floor(maxX) - 1, (int) Math.ceil(minZ), (int) Math.floor(maxZ) - 1);
            return new BorderSnap(minX, maxX, minZ, maxZ, blocks);
        }

        // True when the point is outside the border, using the same test as vanilla: the max edges are exclusive
        public boolean outside(double x, double z) {
            return !(x >= minX && x < maxX && z >= minZ && z < maxZ);
        }
    }

    // The text a player sees when a random spawn was applied to them (the SPAWN text of decision D7, verbatim)
    // B4: one shared constant, so the listener never repeats a text literal and B12 can add msgBorder (the BORDER text) next to it. Fixes the typo the old literal had ("Your have been spawned", bug #22).
    public static final String msgSpawn = "You have been spawned at a random location. You will spawn here by default when you do not have a bed or respawn anchor.";

    // The text a player sees when they were moved back inside the world border (the BORDER text of decision D7, verbatim)
    // S4: border fix. Added here, one task ahead of B12 (Task 16), which planned to add it next to msgSpawn. The join fallback below is one of the two places D7 says it is sent, so it is needed now. B12 only has to use it.
    public static final String msgBorder = "The world border changed, so you were moved back inside it.";

    // The one registration lock: every write to spawnMap for a player who does not have an entry yet happens while holding it
    // B4: without it, two different new players (or two events for one UUID) could each run a search against the same stale map and each register a spawn (bugs #2 and #20). Holding it across the check, the search and the write makes "does this player have a spawn? if not, find and register one" a single step.
    // B4: it is private on purpose. The only way in is assignSpawn, so nothing can write spawnMap for a new player without taking it.
    private final Object lock = new Object();
    // S4: the only way in is tryRegister now (assignSpawn calls it). The lock no longer covers a search, only the check-and-register step, so it is held for microseconds instead of for a whole chunk-generating search.

    // B8: the two hard-coded constants B6 kept here (the attempt cap and the zone half-width) are deleted. They are the spawn.maxTries and protection.radius settings now, read from RandomServerSpawn through the static import (maxTries and protRadius).

    // Reads the live world border and snapshots it
    // B5: new (decision D4). The spawn area is always the live border, read again on every search, so a border resized at any time is followed. The old code cached worldRadius and worldMinX, worldMaxX, worldMinZ and worldMaxZ once in onEnable and never saw a resize.
    // B5: it reads the Bukkit border API, which belongs on the main thread. Until S4 moves the search there it still runs on the login thread, the same as the old world reads did (bug #13).
    // S4: done (bug #13). The only callers are now RSS_BorderGuard (start and its refresh task, both on the main thread), so the login thread reads the published snapshot instead and never calls this.
    public BorderSnap liveBorder() {
        final WorldBorder border = serverWorld.getWorldBorder();
        final Location center = border.getCenter();
        return BorderSnap.of(center.getX(), center.getZ(), border.getSize(), border.getMaxCenterCoordinate());
    }

    // Picks a random block column {blockX, blockZ}, uniform over the whole blocks inside the box, as ints only
    // B5: replaces generateXYSpawnCoords (the name was also wrong, it set X and Z, bug #22). The old generator made doubles with random * (range + 1), which could land one block past the border and always landed on block corners. Ints picked from the inclusive box can never leave it.
    // B5: returns null for an empty box instead of letting nextLong throw, so the pool refill in S4 can call it on a tiny border without dying. nextLong with long bounds also avoids int overflow at the edge of the int range.
    // B5: ThreadLocalRandom is safe on any thread, so this can run on the login thread now and on the main thread after S4.
    public int[] randomColumn(Bounds b) {
        if (b.isEmpty())
            return null;

        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        return new int[]{(int) rng.nextLong(b.minX(), (long) b.maxX() + 1), (int) rng.nextLong(b.minZ(), (long) b.maxZ() + 1)};
    }

    // Checks one block column and returns the spawn for it, or null if the column is not safe. The chunk must already be loaded, and this belongs on the main thread (from S4 on).
    // B5: replaces isSafeBlock, isSafeBiome, checkForAir and the y scan from 63 to 256 (bugs #10, #11 and #16, decision D6, decision D10 part 1). It makes at most 5 world reads: the surface height, the ground block, the biome, and the two body cells.
    // B5: the ground is the column's highest MOTION_BLOCKING block. The old scan took the LOWEST grass block that had two air blocks above it, so a grass floor inside a cave beat the real surface of the same column (and when the surface carried a plant such as short grass it was the only candidate). The player then spawned in the cave, and the protection zone stopped them digging out. MOTION_BLOCKING is the top block that stops movement or holds a fluid, so a cave can never be the top of its column, and leaves, water and overhangs become the top and reject the column because they are not grass. Short grass and flowers do not block motion, so they are skipped and the grass block below stays the ground.
    // B5: the heightmap is passed explicitly. In the CraftBukkit source checked earlier the two-argument getHighestBlockYAt delegates to MOTION_BLOCKING, but that source predates Paper 26.2, so the call spells out what this code relies on. Real-server check: it returns the expected surface in a forest.
    // B5: a spawn chosen this way always has open sky above it, because the ground block is the highest motion-blocking block of its column.
    public SpawnPos checkColumn(int bx, int bz) {
        final int groundY = serverWorld.getHighestBlockYAt(bx, bz, HeightMap.MOTION_BLOCKING);

        // Decision D10 part 1: ground below the minimum height is rejected (river banks, pit and ravine floors). It is an int compare on the height already read, so it costs no extra world read. It cannot see walls, the exit check in S4 covers those.
        if (groundY < minHeight)
            return null;

        // The ground block must be one of the safe blocks. The ground block is read once and its type is compared against the list.
        // B8: safeBlocks is a Set now (the spawn.safeBlocks setting), so the manual loop is a single contains call.
        final Block groundBlock = serverWorld.getBlockAt(bx, groundY, bz);
        if (!safeBlocks.contains(groundBlock.getType()))
            return null;

        // The biome is read at the ground block, with the same ints that are saved (the old (int) casts read a different column for negative coordinates, bug #11).
        // B8: safeBiomes is a Set now (the spawn.safeBiomes setting), so the manual loop is a single contains call.
        final Biome groundBiome = serverWorld.getBiome(bx, groundY, bz);
        if (!safeBiomes.contains(groundBiome))
            return null;

        // The two cells the player occupies are ground + 1 (feet) and ground + 2 (head). The old code checked the same two cells relative to a ground that was one block too high, so the real head cell was never checked (bug #10). The head cell is only read when the feet cell is clear.
        if (!isBodyClear(serverWorld.getBlockAt(bx, groundY + 1, bz)) || !isBodyClear(serverWorld.getBlockAt(bx, groundY + 2, bz)))
            return null;

        return new SpawnPos(bx, groundY, bz);
    }

    // True when a player can stand in this cell: passable, not a liquid, and not on the deny list
    // B5: new helper for checkColumn. Plants such as short grass are passable and are accepted. The deny list (decision D6) rejects passable blocks that still hurt or trap the player. Under MOTION_BLOCKING most solid or liquid blocks would already have become the column's top, so the deny list is the check that does the real work here, and the passable and liquid checks are kept as a second line of defence.
    private boolean isBodyClear(Block cell) {
        return cell.isPassable() && !cell.isLiquid() && !unsafeBlocks.contains(cell.getType());
    }

    // S4: findSpawn is deleted (verdict V3, bug #13). It ran on the async login thread, read the world and the border from there, and held the registration lock for up to maxTries chunk-generating attempts. The same search now runs in RSS_SpawnPool on the main thread using async chunk loads, and the login thread only takes a finished spawn from the pool (assignSpawn below).
    // S4: its attempt cap lives on as maxTries in the pool: after that many failed attempts in a row the pool pauses, and the warning it used to log is logged by the pool.

    // Returns true when the candidate is far enough from every saved spawn, ignoring the spawn of one player if excludeId is given
    // B6: replaces isNotExistingSpawn (bug #9). The old method compared the candidate with each saved spawn, but nothing ever read its answer (and since B5 nothing called it), so a new player could be placed inside another player's zone, where they cannot build. The search now honours the answer.
    // B6: both the candidate and every saved y are the ground block since B5, so the y compare is consistent.
    // B6: pure integer math over spawnMap. It builds no Location and touches no world, so it is safe on any thread, and the concurrent map's iterator never throws while another thread adds an entry. A spawn added during the loop may or may not be seen. That is fine because assignSpawn holds the registration lock for the whole search, so no other registration can run at the same time.
    // B6: excludeId (nullable) is skipped. A re-roll of a stale spawn (B12) passes its owner's id so the owner's own old entry cannot block every column on a small border. A null excludeId skips nobody, because entry.id().equals(null) is false.
    // B6: p must not be null. The only caller passes the result of checkColumn after a null check.
    // S4: the callers are now the pool's refill (main thread, with the candidate from checkColumn) and tryRegister (login thread, with a pooled candidate). Neither passes null, and the method is still pure int math, so both are fine.
    // B8: two rules now, both with settings. Rule 1 is the new spawn.minGap spacing: a candidate is rejected when it is closer than minGap blocks horizontally, meaning BOTH the X distance and the Z distance are below minGap (the larger of the two decides, the same way the protected zone cube works). The y difference is ignored on purpose, so two spawns cannot be stacked above each other. This is the plan's "closer than minGap horizontally", and the plan does not say which distance, so the cube-style one was chosen because it matches the zone test (see the ruling in the delivery notes).
    // B8: rule 2 is the old protected zone cube test, now with protection.radius instead of the hard-coded 16. Because loadSettings keeps minGap at least protRadius, rule 1 already covers every candidate rule 2 would reject, so rule 2 is only a safety net in case the two settings are ever out of step.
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

    // True when the block at (bx, by, bz) in world w lies inside the protected zone of any saved spawn
    // B9: new (bugs #17 and #18, the copy-paste nit of bug #22, decision D5). The six protection handlers each carried their own copy of the same cube test. Each copy built Location objects for every saved spawn on every event, and each ran its world check INSIDE the loop, so an event in the Nether or the End still looped over every saved spawn just to skip each one. All of them now call this one method.
    // B9: the world check comes first and returns at once, so an event in any other world costs one reference compare instead of a loop over every saved spawn (bug #18). Spawns exist only in the overworld: B7 only loads rows of this world, and new ones are made here.
    // B9: pure int math. It builds no Location and reads no world, so it allocates nothing and is safe on any thread.
    // B9: the comparison is the same strict one as before, |block - spawn| < radius on all three axes, so the protected cube is exactly the volume it was (an effective half-width of protRadius - 1, which is 15 for the default of 16). The only difference is that the radius is the protection.radius setting now, not a hard-coded 16 (B8 loaded the setting, but nothing used it for protection until this task).
    // B9: protRadius is copied into a local once, so one call can never compare against two different values (the field is volatile).
    // B9: spawnMap is a ConcurrentHashMap, so the loop never throws while another thread registers a spawn, and a block inside an existing zone is never missed because of it. A spawn added during the loop may or may not be seen, which is fine because it is not a zone until it is in the map.
    // B9: the zone is centred on the saved y, which is the GROUND block since B5, exactly as the old handlers used it.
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
    // B2: one shared builder, so a spawn is the same block centre everywhere. x and z get +0.5 because the saved ints are block corners, and a player standing on a corner overlaps two columns. y is the saved y plus 1, exactly as the old call sites computed it (the meaning of the saved y changes in B5, not here).
    // B2: it returns a new Location on every call, so nothing else holds a reference that another thread could change with set().
    public Location toLocation(RSS_DatabaseManager.PlayerData d) {
        return new Location(serverWorld, d.x() + 0.5, d.y() + 1, d.z() + 0.5);
    }

    // Returns the Location a player respawns at for their saved spawn, after checking that the saved spot is still usable
    // B11: new (bug #19). A saved spawn was valid when it was chosen but is never checked again, so by the time its owner respawns without a bed, a build over it, a flood, a fire or a changed ground block can have made it unusable, and toLocation alone would put the player inside the obstruction (or into water or fire) at feet level.
    // B11: the spot counts as intact when the saved ground block is still one of the safe blocks and the two cells above it (feet and head) are still clear. That is the rule checkColumn applies when a spawn is chosen (the same safeBlocks set and the same isBodyClear helper), so choosing a spawn and respawning at it agree on what a usable spot is.
    // B11: ruling (the plan only says the two cells above must be "passable"). isBodyClear also refuses liquids and the deny-listed blocks, because Bukkit counts water, lava and fire as passable, so a plain passable test would respawn a player inside a flooded spot or in fire.
    // B11: an intact spot is returned exactly as toLocation builds it, so a spawn nobody touched behaves as it did before this task, and it costs three block reads and no surface scan.
    // B11: otherwise the player is placed on the surface of the SAME column (the highest motion-blocking block, plus one, centred on the block like toLocation does). The column is kept on purpose: the player stays at their own spawn and inside its protected zone, and nothing is written here, so the saved row and the zone do not change. A ground block that only changed type with nothing built over it (grass turned to a path or to dirt) gives the same spot as before, because the top of that column is still the ground.
    // B11: ruling (the plan writes the two-argument getHighestBlockYAt). The heightmap is passed explicitly as MOTION_BLOCKING, like checkColumn does, so every surface lookup in the plugin means the same thing.
    // B11: ruling (the plan does not cover it). A column with no blocks at all reads one below the world's minimum height, which would put the player at the very bottom of the void, so that case returns the saved spot unchanged (the plan wants a location every time, and nothing better exists).
    // B11: the surface found this way is not checked again. It can be water, leaves or lava, which the plan accepts.
    // B11: main thread only, because it reads the world. It touches only the saved spot's own column, so at most that one chunk is loaded, and an unloaded chunk is loaded synchronously, which the plan accepts for a single respawn (the player is about to be placed there, so the chunk is needed anyway). d must not be null.
    // B11: called by the respawn handler for a player who has no bed or anchor and has a saved spawn. Task 16 (B12) calls it from its respawn rule as well.
    public Location safeRespawn(RSS_DatabaseManager.PlayerData d) {
        // The ground block first, then the feet cell, then the head cell. The && chain stops at the first failure, so a spot that fails early does not read the rest.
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

        // Stand on top of the highest block, centred like toLocation (x + 0.5, z + 0.5), in the same world.
        return new Location(serverWorld, d.x() + 0.5, topY + 1, d.z() + 0.5);
    }

    // Where a player was put by the border fallback, and which step of the fallback order put them there
    // S4: border fix 2. A small immutable record so the join and respawn handlers can word their log line for the step that was used (the world spawn, or the surface at the world origin) without asking the guard a second time. atOrigin is false for the world spawn.
    public record Landing(Location where, boolean atOrigin) {}

    // The temporary landing for a player who cannot be placed at a random spawn that is inside the world border
    // S4: border fix (death loop after a border shrink). When no usable random spawn exists, a player ends up at a spot the server picked: the world spawn (new player at join, respawn without a row), their logout position (returning player without a row), or a saved spawn left outside by a shrink. After a shrink that spot can be outside the border, where border damage kills them and the respawn puts them straight back, forever.
    // S4: border fix 2 (the three-step order the owner asked for). Steps one and two happen here and step three in the guard: (1) a random spawn inside the border is used as it is, so a target inside the border returns null and the caller keeps it. (2) A target outside the border goes to the WORLD SPAWN when the world spawn is inside the border. (3) Only when the world spawn is outside the border too does the player go to the surface at the WORLD ORIGIN. The origin is never used while the world spawn is inside the border. The first version of this method skipped step two and sent every player to the origin.
    // S4: it returns null, meaning "leave the player's location alone", when the target is not in the overworld (the border does not apply there), when the target is already inside the border (nothing to fix), or when neither landing exists (the world spawn and the origin are both outside the border, or the origin column is empty, see RSS_BorderGuard).
    // S4: temporary by design: nothing is registered or saved, so the next join tries for a real random spawn again. Task 16 (B12) uses the same two landings as the last steps of its rescue, respawn and join rules.
    // S4: safe on any thread. It reads only the published snapshots and builds Locations, so the async login thread may call it. The target's world is compared by reference, which is a plain getter and not a world read. The border is read once for the target test and once inside each landing, and each read is a valid snapshot of its moment, so a border published in between can only make the answer one that was right a moment ago.
    public Landing borderFallback(Location target) {
        if (target == null || target.getWorld() != serverWorld)
            return null;
        if (!borderGuard.snap().outside(target.getX(), target.getZ()))
            return null;

        // Step two: the world spawn, centred on its block, when it is inside the border
        final RSS_BorderGuard.PointD spot = borderGuard.spawnLanding();
        if (spot != null)
            return new Landing(new Location(serverWorld, spot.x(), spot.y(), spot.z()), false);

        // Step three: the world spawn is outside the border (spawnLanding was null), so the surface at the world origin is the last resort
        final RSS_BorderGuard.PointD origin = borderGuard.originLanding();
        if (origin == null)
            return null;
        return new Landing(new Location(serverWorld, origin.x(), origin.y(), origin.z()), true);
    }

    // The exit check (decision D10 part 2): proves a player can walk out of the protected zone around a spawn
    // S4: new. The zone around a saved spawn cannot be dug through by its owner, so a spawn at the bottom of an open-sky pit, in a ring of lava or on a pillar would trap them. The check walks four straight lines (north, east, south, west), each protRadius steps long (the first step that is outside the zone), and accepts the spawn as soon as ONE line is walkable. A walkable line is itself a path out, so a spawn that passes can never be a trap under these rules (the check is conservative: some free spots are rejected, for example a spawn with a tree trunk on all four lines).
    // S4: the three rules below are constants, not settings, as the plan says. The names must not match any setting name, because this file static-imports the settings.
    // S4: the highest step UP between two neighbouring columns. A player can step up one block without jumping.
    private static final int exitStepUp = 1;

    // S4: the largest drop DOWN between two neighbouring columns. Three blocks is the most a player can fall without taking damage.
    private static final int exitDropMax = 3;

    // S4: top blocks a walker may not step onto, because they hurt or kill
    private static final Set<Material> exitBlockedTops = Collections.unmodifiableSet(EnumSet.of(Material.LAVA, Material.MAGMA_BLOCK, Material.CACTUS));

    // S4: the four straight lines as {dx, dz}: north (z - 1), east (x + 1), south (z + 1), west (x - 1), in that fixed order
    private static final int[][] exitDirs = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};

    // True when the exit check applies to this spawn, false when its ground biome is in spawn.rayExemptBiomes
    // S4: new. The exempt biomes are the tree-dense ones (decision D10), where trunks block the straight lines so often that the check would reject almost every spot. The minimum height rule still applies there. Main thread, chunk loaded (one biome read).
    public boolean needsExitCheck(SpawnPos p) {
        return !rayExemptBiomes.contains(serverWorld.getBiome(p.x(), p.y(), p.z()));
    }

    // The chunks the four lines read, as {chunkX, chunkZ}, the spawn's own chunk first. A plus shape: the chunk row and the chunk column through the spawn, out to protRadius blocks each way.
    // S4: new. For protection.radius 16 this is always exactly 5 chunks (3 in the row, 3 in the column, one shared), for 24 it is 7. The pool loads and tickets exactly these chunks before checkExit runs. Pure int math (>> 4 floors, so negative coordinates are right), safe on any thread.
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

    // Runs the exit check. Main thread, and every chunk from exitChunks must already be loaded and ticketed.
    // S4: new. It NEVER loads a chunk: if any chunk of the plus is not loaded it returns false, which the pool counts as a miss. A synchronous chunk load here would stall the main thread, and an unloaded chunk could not be read honestly anyway.
    // S4: the heightmap ignores leaves (MOTION_BLOCKING_NO_LEAVES) because a player walks under a canopy, while trunks still count. Counting leaves would reject almost every forest spot (the plan's sandbox model: 85% of columns at four trees per hundred columns). Whether this heightmap really skips leaves on 26.2 is a real-server check.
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
    // S4: new. A step is walkable when its column is at most exitStepUp above and at most exitDropMax below the previous column (the first step compares with the spawn's own ground), and its top block is not lava, magma or cactus. A column with no blocks at all reads as a huge drop and fails the line.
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

    // Registers a pooled candidate for a player, if the player still has no spawn and the candidate is still valid. Never blocks, any thread.
    // S4: new. Returns the entry now stored for the player: the new one when this call registered it, the existing one when the player already had a spawn (any existing entry counts as valid in S4, B12 swaps in a staleness test), or null when the candidate was rejected (outside the border now, or overlapping another saved spawn).
    // S4: everything runs while holding the registration lock: the re-check, the spawnMap write and databaseManager.queueInsert. Keeping the queue call inside the SAME lock hold keeps the writer's order equal to the map's order (S2's ordering rule), and queueInsert never blocks, so holding the lock over it is safe.
    // S4: the candidate was valid when the pool made it, but saved spawns may have been added since (another player took a nearby spot), so isFreeSpot runs again here. The border test is repeated for the same reason: the border may have shrunk after the pool handed the candidate out.
    public RSS_DatabaseManager.PlayerData tryRegister(UUID id, SpawnPos cand) {
        synchronized (lock) {
            final RSS_DatabaseManager.PlayerData existing = spawnMap.get(id);
            // B12: only a VALID entry ends the call. An entry outside the current border (stale) is replaced below by the candidate, inside this same lock hold, so a re-roll, a join and a respawn can never register two spawns for one player.
            if (existing != null && !borderGuard.isStale(existing))
                return existing;

            if (!borderGuard.snap().blocks().contains(cand.x(), cand.z()))
                return null;
            if (!isFreeSpot(cand, id))
                return null;

            final RSS_DatabaseManager.PlayerData fresh = new RSS_DatabaseManager.PlayerData(id, cand.x(), cand.y(), cand.z());

            // Memory first. putIfAbsent never overwrites, so even if something wrote the entry without taking the lock, the existing entry wins and nothing is persisted twice.
            // B12: a stale entry is replaced with replace(id, existing, fresh), which only succeeds while the map still holds exactly the entry that was judged stale, so a write that skipped the lock can never be overwritten blindly. A missing entry still uses putIfAbsent as before. Either way a lost race returns the entry that is there now and persists nothing. INSERT OR REPLACE (B7) overwrites the old row of a replaced entry.
            if (existing == null) {
                final RSS_DatabaseManager.PlayerData prior = spawnMap.putIfAbsent(id, fresh);
                if (prior != null)
                    return prior;
            } else if (!spawnMap.replace(id, existing, fresh)) {
                return spawnMap.get(id);
            }

            // Then persist, through the plugin's own writer thread, inside the same lock hold (S2's ordering rule).
            databaseManager.queueInsert(fresh);
            return fresh;
        }
    }

    // Returns the player's saved spawn, or takes a ready one from the pool, registers it in memory and queues it to be saved. Returns the existing entry untouched if there already is one, and null when no spawn could be given in time.
    // S4: replaces assignSpawn(UUID) (verdict V3, bug #13, decision D3). It no longer searches. The pool already did the world work on the main thread, so this method only waits for a finished candidate, and it waits OUTSIDE the registration lock so one slow wait never holds back another login.
    // S4: flow: existing entry wins. Otherwise take a candidate until the deadline (waitMs in total), then tryRegister it. If tryRegister rejects the candidate (another player took a nearby spot first), that candidate is dropped and another is taken. If another thread registered this player in the meantime, the unused candidate goes back to the pool so it is not wasted.
    // S4: on timeout it returns null. Nothing is registered or saved, the join handler leaves the default location alone for that session, and the next join tries again (decision D3). The vanilla spawn is never saved as someone's spawn.
    // S4: never call it from the main thread: the pool's take refuses to wait there, so a main-thread call would just fail.
    // B12: renamed from assignSpawn (plan Task 16). The same search, but silent when no spawn is available, and a stale entry no longer counts as a spawn. The re-roll worker calls this one, because it retries every sweep and a warning per player per sweep would flood the console. assignSpawn below wraps it and adds the warning for the join handler.
    public RSS_DatabaseManager.PlayerData tryAssign(UUID id, long waitMs) {
        // Lock-free fast path: a player who already has a spawn never touches the pool.
        final RSS_DatabaseManager.PlayerData known = spawnMap.get(id);
        // B12: a stale entry (outside the border) is not a spawn, so it does not take the fast path. tryRegister replaces it.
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

            // The entry is ours when it holds the candidate's own spot. Otherwise another thread registered this player first, so the candidate is unused.
            if (result.x() == cand.x() && result.y() == cand.y() && result.z() == cand.z())
                return result;

            spawnPool.giveBack(cand);
            return result;
        }

        return null;
    }

    // Returns the player's valid saved spawn, or gets one from the pool, and logs a warning when none could be given in time
    // B12: new wrapper (plan Task 16). The body of the old assignSpawn is tryAssign above now, and it stays silent. The join handler still calls this method, so a player who must be moved NOW and gets nothing still produces the warning that names them.
    public RSS_DatabaseManager.PlayerData assignSpawn(UUID id, long waitMs) {
        final RSS_DatabaseManager.PlayerData got = tryAssign(id, waitMs);
        if (got != null)
            return got;

        // S4: replaces the "found no free safe spawn after N attempts" line findSpawn logged. The pool logs the pause itself, this line names the player who went without.
        databaseManager.logger.warning("RandomServerSpawn could not give player " + id + " a random spawn within " + waitMs + " ms because the spawn pool had no free safe spot ready, so nothing was saved. A new player gets the default spawn for this session and a returning player stays where they logged out. Their next join tries again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
        return null;
    }
}
