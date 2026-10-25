package com.github.thymaker.randomServerSpawn;

// S2: the org.bukkit.Bukkit and org.bukkit.plugin.java.JavaPlugin imports are removed. Their only use was the async scheduler call in assignSpawn, which now goes through databaseManager.queueInsert.
// B5: HeightMap (the surface lookup), WorldBorder (the live border read) and ThreadLocalRandom (the column picker) are added. Waterlogged is removed together with the waterlogged check, which could never matter for a grass block.
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.WorldBorder;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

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

    // The one registration lock: every write to spawnMap for a player who does not have an entry yet happens while holding it
    // B4: without it, two different new players (or two events for one UUID) could each run a search against the same stale map and each register a spawn (bugs #2 and #20). Holding it across the check, the search and the write makes "does this player have a spawn? if not, find and register one" a single step.
    // B4: it is private on purpose. The only way in is assignSpawn, so nothing can write spawnMap for a new player without taking it.
    private final Object lock = new Object();

    // The most attempts one search makes before it gives up
    // B6: new (bug #8). Hard-coded here, as the plan says. B8 replaces it with the spawn.maxTries setting (default 25) and renames the use to maxTries. It is deliberately not called maxTries yet: B8 adds a static of that name to RandomServerSpawn, and a same-named member here would silently shadow that static import and keep using 25.
    // B6: 25 attempts is the plan's cap. Each attempt can generate a chunk, so the cap bounds the time one search can hold the registration lock (see findSpawn).
    private static final int triesCap = 25;

    // The half-width of a protected zone: a block is inside a zone when it is strictly less than this many blocks away on every axis, so the effective radius is zoneRadius - 1 (15)
    // B6: new. It is the 16 that isNotExistingSpawn and the six protection handlers hard-code. B8 replaces it with the protection.radius setting (protRadius). Not named protRadius for the same shadowing reason as triesCap. The handlers keep their own 16 until B9 collapses them into one helper.
    private static final int zoneRadius = 16;

    // Reads the live world border and snapshots it
    // B5: new (decision D4). The spawn area is always the live border, read again on every search, so a border resized at any time is followed. The old code cached worldRadius and worldMinX, worldMaxX, worldMinZ and worldMaxZ once in onEnable and never saw a resize.
    // B5: it reads the Bukkit border API, which belongs on the main thread. Until S4 moves the search there it still runs on the login thread, the same as the old world reads did (bug #13).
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
        final Block groundBlock = serverWorld.getBlockAt(bx, groundY, bz);
        boolean groundSafe = false;
        for (Material safeBlock : safeBlocks) {
            if (groundBlock.getType() == safeBlock) {
                groundSafe = true;
                break;
            }
        }
        if (!groundSafe)
            return null;

        // The biome is read at the ground block, with the same ints that are saved (the old (int) casts read a different column for negative coordinates, bug #11).
        final Biome groundBiome = serverWorld.getBiome(bx, groundY, bz);
        boolean biomeSafe = false;
        for (Biome safeBiome : safeBiomes) {
            if (groundBiome == safeBiome) {
                biomeSafe = true;
                break;
            }
        }
        if (!biomeSafe)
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

    // Searches for a safe, free spawn column inside the live border and returns it, or null when none was found
    // B6: replaces findOriginSpawn (bugs #8 and #9). The old loop never ended when no column could pass (a small, crowded or no-safe-biome world), so the login thread hung while it held the registration lock, and it had no overlap gate (the old one never rejected anything). This version makes at most triesCap attempts. Each turn of the loop is one attempt: one randomColumn, one checkColumn and, when the column passes, one isFreeSpot.
    // B6: a turn where checkColumn passes but isFreeSpot rejects still counts as an attempt, so the cap also bounds the work on a crowded border.
    // B6: a failed search returns null, never a half result. assignSpawn then registers and saves nothing, the join handler leaves the default location alone, and that player's next join searches again (decision D3). The vanilla spawn is never saved as someone's spawn.
    // B6: the border is read again on every attempt, as in B5, so a resize during the search is followed (decision D4). An empty border returns null at once without using an attempt, because no column can ever pass there. That path logs nothing, as before.
    // B6: isFreeSpot gets a null excludeId on purpose. This search only runs for a player who has no entry yet, so there is no old entry of theirs to ignore. A re-roll of a stale spawn (B12) passes the owner's id instead.
    // B6: interim limits that S4 removes. It still runs on the login thread, so it reads the border and the world off the main thread (bug #13), and assignSpawn still calls it while holding the registration lock. A failing search (up to triesCap attempts, each of which can generate a chunk) therefore holds back every other new player until it ends. S4 moves the world work to the main thread and deletes this method.
    public SpawnPos findSpawn() {
        for (int attempt = 0; attempt < triesCap; attempt++) {
            final Bounds area = liveBorder().blocks();
            if (area.isEmpty())
                return null;

            final int[] column = randomColumn(area);
            final SpawnPos found = checkColumn(column[0], column[1]);
            if (found != null && isFreeSpot(found, null))
                return found;
        }

        // B6: the cap ran out, so say so once per failed search. This is the only trace an admin gets of a player who was not given a random spawn. It also covers a returning player with no saved row (decision D3), who is not moved and so does not get the default spawn either. The logger is the plugin's own, which is thread-safe, so logging from the login thread is fine. databaseManager is set before any event can reach this method (S1 boot order).
        databaseManager.logger.warning("RandomServerSpawn found no free safe spawn after " + triesCap + " attempts inside the world border, so no random spawn was assigned and nothing was saved. A new player gets the default spawn for this session, and a returning player stays where they logged out. Their next join searches again. If this repeats, the border may be small or crowded, or the area may hold few safe columns.");
        return null;
    }

    // Returns true when the candidate lies outside every saved protected zone, ignoring the zone of one player if excludeId is given
    // B6: replaces isNotExistingSpawn (bug #9). The old method compared the candidate with each saved spawn, but nothing ever read its answer (and since B5 nothing called it), so a new player could be placed inside another player's zone, where they cannot build. The search now honours the answer.
    // B6: it is the same cube test the protection handlers use: strictly less than zoneRadius on each of the three axes. Both the candidate and every saved y are the ground block since B5, so the y compare is consistent. The test is symmetric, so two accepted spawns are always at least zoneRadius apart on some axis.
    // B6: pure integer math over spawnMap. It builds no Location and touches no world, so it is safe on any thread, and the concurrent map's iterator never throws while another thread adds an entry. A spawn added during the loop may or may not be seen. That is fine because assignSpawn holds the registration lock for the whole search, so no other registration can run at the same time.
    // B6: excludeId (nullable) is skipped. A re-roll of a stale spawn (B12) passes its owner's id so the owner's own old entry cannot block every column on a small border. A null excludeId skips nobody, because entry.id().equals(null) is false.
    // B6: p must not be null. The only caller passes the result of checkColumn after a null check.
    public boolean isFreeSpot(SpawnPos p, UUID excludeId) {
        for (RSS_DatabaseManager.PlayerData taken : spawnMap.values()) {
            if (taken.id().equals(excludeId))
                continue;

            if (Math.abs(p.x() - taken.x()) < zoneRadius && Math.abs(p.y() - taken.y()) < zoneRadius && Math.abs(p.z() - taken.z()) < zoneRadius)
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
    // B4: interim limits that later tasks remove. The search runs on the login thread inside the lock (S4 moves world work to the main thread and the lock then only guards the registration). B6: findSpawn now has an attempt cap, so a world with no safe spot no longer hangs the search. The lock is still held for the whole search, so a failing search (up to triesCap attempts, each of which can generate a chunk) still holds back other new players until S4.
    // B4: never call this with a null id (the join handler returns before it) and never from the main thread, because the search can take long.
    public RSS_DatabaseManager.PlayerData assignSpawn(UUID id) {
        synchronized (lock) {
            // Another thread may have registered this player while this one waited for the lock, so check again inside it.
            final RSS_DatabaseManager.PlayerData existing = spawnMap.get(id);
            if (existing != null)
                return existing;

            // One search, locals only (B3), returned as whole blocks.
            // B6: findSpawn replaces findOriginSpawn. It runs here, inside the lock, so its isFreeSpot gate always sees every registered spawn: two different new players are searched one after the other and the second one is checked against the first one's zone (bug #9).
            final SpawnPos foundPos = findSpawn();

            // B5: findSpawn returns null when the live border holds no whole block (a tiny or fractional border). Nothing is registered or saved then, the join handler leaves the default location alone, and the next join tries again (decision D3).
            // B6: the same null path now also covers a search that used up its attempts, whether the columns were unsafe or all inside other players' zones. No entry is put in spawnMap and queueInsert is not called, so that player has no row and is searched again at their next join.
            if (foundPos == null)
                return null;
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
