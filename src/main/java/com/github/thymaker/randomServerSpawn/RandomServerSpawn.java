package com.github.thymaker.randomServerSpawn;

import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
// B8: NamespacedKey and Registry turn a biome name from config.yml into a Biome (Biome is a registry entry on current Paper, not a plain enum), and FileConfiguration is the type getConfig() returns.
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
// B8: Collections, LinkedHashSet, List, Locale and Function are used by the settings loader below (read-only sets, name lookup).
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
// S1: Level is used to log the full exception (with its stack trace) when the database boot fails.
import java.util.logging.Level;

public final class RandomServerSpawn extends JavaPlugin {

    // Global variables

    // World variables for accessing coordinates
    public static World serverWorld;

    // The id of the overworld as text, set once in onEnable and read by the database code
    // B7: new (bug #14, plan Task 12). Every saved row stores it in the world column, and the loader only reads rows whose world column equals it, so spawns saved in a replaced world are never loaded into a new one. It is cached here because the writer thread and the login threads must never call the world (a Bukkit API call off the main thread). It is written once on the main thread before the database boot and read from other threads, so it is volatile.
    public static volatile String worldKey;

    // B5: deleted worldRadius, worldMinX, worldMaxX, worldMinZ and worldMaxZ (decision D4). They were computed once in onEnable, so a border resized later was never followed. The search now reads the live border on every attempt (RSS_SpawnFunctions.liveBorder).

    // B3: deleted the shared scratch statics x, y, z, safeBlockLocation, safeBlockLocationPlueOne, safeBlockLocationPlueTwo, foundBlock, foundBiome and playerID (bug #3). Every search and every async save wrote and read them, so two new players joining in the same tick could overwrite each other's coordinates and id: the first player was never saved (confirmed in the review simulation) and, if two join handlers ever overlap, a search could walk another player's column. The search now keeps its values in local variables and returns them, and the save receives its own PlayerData (see RSS_SpawnFunctions and RSS_DatabaseManager).
    // B3: the import of org.bukkit.Location was removed with them because nothing else in this file uses it.

    // B8: the default value of every setting. They are used before loadSettings runs, when config.yml is missing a key, and when a value is invalid.
    // B8: new (bug #5, the configurable parts, decision D4). They match the shipped config.yml and the values the code hard-coded before this task, so a plugin with no config behaves exactly as it did. They are private constants, so the settings below can fall back to them but nothing can change them.
    private static final int defMinGap = 64;
    private static final int defMaxTries = 25;
    private static final int defProtRadius = 16;
    private static final int defGraceTicks = 200;
    private static final int defMinHeight = 63;
    // S4: defaults of the two pool settings (decision D4: poolSize 2, takeWaitMs 5000).
    private static final int defPoolSize = 2;
    private static final int defTakeWaitMs = 5000;
    private static final String defBypassPerm = "randomserverspawn.bypass";
    private static final Set<Material> defSafeBlocks = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Material.GRASS_BLOCK)));
    private static final Set<Material> defUnsafeBlocks = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Material.FIRE, Material.SOUL_FIRE, Material.SWEET_BERRY_BUSH, Material.COBWEB, Material.POWDER_SNOW, Material.WITHER_ROSE, Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY)));
    private static final Set<Biome> defSafeBiomes = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Biome.PLAINS, Biome.FOREST, Biome.DARK_FOREST, Biome.TAIGA, Biome.JUNGLE, Biome.SAVANNA)));
    private static final Set<Biome> defRayExempt = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Biome.FOREST, Biome.DARK_FOREST, Biome.JUNGLE, Biome.TAIGA)));

    // B8: the live settings, read from config.yml once in onEnable by loadSettings. They are written only there, before any listener is registered, and read from the main thread and (until S4 moves the search) the login thread, so each field is volatile and each set is an unmodifiable copy that nothing can change after it is published.
    // B8: spawn.minGap, the closest two saved spawns may be horizontally (the larger of the X and Z distance), always at least protRadius.
    public static volatile int minGap = defMinGap;

    // B8: spawn.maxTries, the most attempts one spawn search makes. It replaces the hard-coded 25 that B6 kept in RSS_SpawnFunctions.
    public static volatile int maxTries = defMaxTries;

    // B8: protection.radius, the half-width of a protected zone (effective radius is one less, because the comparison is strict). isFreeSpot uses it from now on. The six protection handlers keep their own hard-coded 16 until B9 collapses them into one helper that reads this.
    public static volatile int protRadius = defProtRadius;

    // B8: rescue.graceTicks, how long a rescued player is shielded from world border damage (decision R2). Loaded now, used by the border guard in B12.
    public static volatile int graceTicks = defGraceTicks;

    // The lowest y a spawn's ground block may have
    // B5: new (decision D10 part 1). 63 is the floor the old search already had (it scanned upward from y=63), so this keeps that floor now that the surface is read directly. It rejects river banks and the floors of pits and ravines cut below sea level.
    // B8: now the spawn.minHeight setting. A value above the world's maximum height is refused with a warning, and a value at or below the world's minimum height is valid and turns the rule off (superflat or other low-ground worlds, where 63 would reject every column).
    public static volatile int minHeight = defMinHeight;

    // B8: protection.bypassPermission, the permission that lets a player ignore spawn protection and the border rescue. Loaded now, used by B9, B10 and B12.
    public static volatile String bypassPerm = defBypassPerm;

    // List of predefined materials that are safe
    // B8: now the spawn.safeBlocks setting, and a Set instead of an array so checkColumn can test it with contains.
    public static volatile Set<Material> safeBlocks = defSafeBlocks;

    // List of predefined biomes that are safe
    // B8: now the spawn.safeBiomes setting, and a Set instead of an array.
    public static volatile Set<Biome> safeBiomes = defSafeBiomes;

    // Blocks that must not be in the two cells a player occupies at a spawn (feet and head), even though a player can walk into them
    // B5: new (decision D6). The cells must be passable, but fire, soul fire, sweet berry bushes, cobwebs, powder snow, wither roses and the portal blocks are all passable and all still hurt, trap or teleport the player.
    // B8: now the spawn.unsafeBlocks setting. It is no longer final because loadSettings assigns it. An empty list is valid and means nothing is denied.
    public static volatile Set<Material> unsafeBlocks = defUnsafeBlocks;

    // B8: spawn.rayExemptBiomes (decision D10), the biomes where the walk-out exit check is skipped because they are tree-dense. Loaded now, used by the spawn pool in S4. An empty list is valid and means the exit check applies everywhere.
    public static volatile Set<Biome> rayExemptBiomes = defRayExempt;

    // S4: spawn.poolSize, how many ready spawns the pool keeps in stock (decision D4, default 2). New settings read once by loadSettings, like the others.
    public static volatile int poolSize = defPoolSize;

    // S4: spawn.takeWaitMs, the longest a login waits for a ready spawn, in milliseconds (decision D4, default 5000). After that the player gets the default spawn for the session and nothing is saved.
    public static volatile int takeWaitMs = defTakeWaitMs;

    // Variables of classes
    public static RSS_SpawnFunctions functions = new RSS_SpawnFunctions();
    public RSS_SpawnControlListeners listeners = new RSS_SpawnControlListeners(this);
    public static RSS_DatabaseManager databaseManager;

    // S4: the border snapshot holder and the spawn pool, shared singletons created in onEnable. They are volatile because the login thread reads spawnPool and borderGuard through RSS_SpawnFunctions while the main thread created them.
    public static volatile RSS_BorderGuard borderGuard;
    public static volatile RSS_SpawnPool spawnPool;

    // Map of every saved spawn, keyed by player UUID, loaded from and mirrored to the player.db file
    // B2: replaces the plain ArrayList playerDataList (bug #4). The list was written by async load and insert tasks while 9 listener loops read it on other threads, which can throw ConcurrentModificationException inside an event handler, and a handler that throws never cancels its event, so protection would be skipped.
    // B2: a ConcurrentHashMap never throws that during iteration and gives direct lookup by UUID instead of scanning a list.
    // B2: it is final and created here instead of being assigned in onEnable, so no thread can ever see a null or half-built map. onEnable clears it instead of replacing it.
    public static final ConcurrentHashMap<UUID, RSS_DatabaseManager.PlayerData> spawnMap = new ConcurrentHashMap<>();

    // Datasource for MySql
    public HikariDataSource playerDataSource = new HikariDataSource();

    @Override
    public void onLoad() {
        // Creates db file
        getDataFolder().mkdirs();
        // B7: the URL prefix is lowercase and the path is absolute (bug #14 and the JDBC: nit of bug #22). The uppercase prefix only worked if a driver happened to compare case-insensitively, and File.toString gave a path relative to wherever the server was started from.
        this.playerDataSource.setJdbcUrl("jdbc:sqlite:" + new File(getDataFolder(), "player.db").getAbsolutePath());

        // B7: the driver class is named explicitly. Without it Hikari asks DriverManager to find a driver for the URL, which depends on which class loader registered it. With the name, Hikari loads the class itself (the SQLite driver is bundled with the server, so a missing class fails the boot loudly through S1).
        this.playerDataSource.setDriverClassName("org.sqlite.JDBC");

        // B7: one connection only. SQLite locks the whole file for each write, so a larger pool (the Hikari default is 10) can only produce "database is locked" errors. One connection matches the single RSS-DB writer thread (S2), and the load in onEnable runs before any player can join, so the two never compete.
        this.playerDataSource.setMaximumPoolSize(1);
    }

    @Override
    public void onEnable() {
        // Plugin startup logic

        // Set default values of global variables using data from the loaded world

        // Stores the value of the overworld
        serverWorld = Bukkit.getWorlds().getFirst();

        // B8: settings (bug #5, decision D4). saveDefaultConfig writes the shipped config.yml into the plugin folder on the first start and never overwrites an existing file. loadSettings then reads it.
        // B8: this runs right after serverWorld is set and before the database boot, on purpose. The plan's S1 boot order lists settings first, but the spawn.minHeight limits are read from the world, so the world has to exist. It is before the database boot so a bad config can never touch the database. loadSettings never throws for a bad value: it logs a warning and uses the default.
        saveDefaultConfig();
        loadSettings();

        // B7: cache the world id once, on the main thread, after serverWorld is set and before the database boot below (bug #14). The database load filters rows by it and every save writes it, and neither may call the world themselves.
        worldKey = serverWorld.getUID().toString();

        // B5: removed the one-time copy of the world border into worldRadius, worldMinX, worldMaxX, worldMinZ and worldMaxZ (decision D4). The search reads the live border itself on every attempt, so there is nothing to cache at startup.

        // B3: removed the startup setup of the deleted statics (the world-spawn defaults for x, y and z, the three safe-block Locations, foundBlock and foundBiome). Nothing reads them any more, because every search now starts from its own random coordinates and keeps its own locals (bug #3).

        // Creates the database manager
        // S1: building the manager does no I/O. The Hikari pool opens its first connection lazily, inside createPlayerTables() below, so a missing driver or an unusable db file surfaces there and is handled by the try/catch.
        databaseManager = new RSS_DatabaseManager(this.playerDataSource, getLogger());

        // B2: empty the map on every enable. The old code reset the list by assigning a new ArrayList here; the map is final now, so clear() keeps that behaviour and stops entries left from an earlier enable of the same loaded class (for example a disable followed by an enable) from lingering.
        // S1: it now runs before the load on purpose, so the load always starts from an empty map.
        spawnMap.clear();

        // S1: ordered, synchronous boot (V1, V4, bug #6). This used to be three runTaskAsynchronously tasks (create table, load rows, register listeners) with no ordering between them, so the load could run before the table existed and an early join could reach a handler before the data was loaded. The db is one small local file and no player can join before onEnable returns, so running on the main thread costs almost nothing and gives a hard guarantee: table, then load, then listeners.
        try {
            databaseManager.createPlayerTables();
            databaseManager.getPlayerData();
        } catch (Exception e) {
            // S1: failure policy. Any exception from the database boot (an SQLException, a missing driver or a Hikari pool initialisation failure, which is a RuntimeException) is fatal for the plugin. Before this change the failure was logged without its stack trace (or lost in the async task) and the plugin kept running with an empty map, so every returning player would be handed a new random spawn in memory that disagreed with their saved row (bug #2 and decision D3).
            getLogger().log(Level.SEVERE, "RandomServerSpawn could not load its spawn database, so the plugin is being disabled. Saved spawns were NOT changed. Fix the problem (see the exception below) and restart.", e);

            // S1: a failure half way through the load can leave some rows in the map. Empty it so no partial data can ever be seen.
            spawnMap.clear();

            // S1: disabling unregisters this plugin's listeners and stops its tasks. The listeners are not registered yet at this point anyway, because registration is the last step below and the return skips it.
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // S4: the border guard and the spawn pool (verdict V3, bug #13). Built, linked and started HERE, before the listeners are registered, so no join event can ever reach a handler while spawnPool or the border snapshot is still missing.
        // S4: ruling, deviates from the plan's order. The plan registers the listeners first and creates the guard and pool after, which leaves a small window in which a join would hit a null spawnPool. Creating them first costs nothing (the listeners were already registered last so that the map is loaded, and that guarantee is kept).
        // S4: the guard starts before the pool because the pool's first attempt reads the guard's snapshot. attach() links them after construction so neither needs the other to exist first.
        borderGuard = new RSS_BorderGuard(this, functions);
        spawnPool = new RSS_SpawnPool(this, functions, borderGuard::snap);
        borderGuard.attach(spawnPool);
        borderGuard.start();
        spawnPool.start();

        // Player Spawn listener
        // S1: registered synchronously and last, so every event after onEnable sees a fully loaded map (V4). It registers the existing 'listeners' field. The old code built a second 'new RSS_SpawnControlListeners(this)' here and left the field unused (bug #22), so there were two instances and only the second was ever active.
        // S4: "last" now means after the guard and the pool too, see above.
        getServer().getPluginManager().registerEvents(listeners, this);

        // B12: the border guard is a listener now (plan Task 16): it reacts to the border events, shields a rescued player from border damage and forgets a player who quits. It is registered last, after the guard has started (it took its snapshots in start() above) and after the data is loaded, so no border event can reach it before it is ready.
        getServer().getPluginManager().registerEvents(borderGuard, this);
    }

    // Reads every setting from config.yml into the static fields, with a warning and the default for anything invalid
    // B8: new (bug #5, the configurable parts, decision D4). Nothing is assigned until every value has been checked, so a half-validated set of settings is never visible. There is deliberately no spawn centre or radius setting: the spawn area is always the live world border.
    // B8: a key that is missing is not an error and uses the default silently (an older config.yml simply lacks newer keys). A key that is present but wrong logs one warning and uses the default.
    private void loadSettings() {
        final FileConfiguration cfg = getConfig();

        final int newTries = readInt(cfg, "spawn.maxTries", defMaxTries, true);
        final int newRadius = readInt(cfg, "protection.radius", defProtRadius, true);
        final int newGrace = readInt(cfg, "rescue.graceTicks", defGraceTicks, true);
        // S4: the two pool settings, both must be positive whole numbers like the other counts (a pool of 0 or a wait of 0 would make every new login fail).
        final int newPool = readInt(cfg, "spawn.poolSize", defPoolSize, true);
        final int newWait = readInt(cfg, "spawn.takeWaitMs", defTakeWaitMs, true);

        // B8: two protected zones may not overlap, so the gap must be at least the radius. When it is not, the plan says to fall back to the default, but the default (64) is itself too small if protection.radius was raised above it, so the fallback is the larger of the two.
        int newGap = readInt(cfg, "spawn.minGap", defMinGap, true);
        if (newGap < newRadius) {
            final int fixedGap = Math.max(defMinGap, newRadius);
            getLogger().warning("Setting spawn.minGap (" + newGap + ") is smaller than protection.radius (" + newRadius + "), so two protected zones could overlap. Using " + fixedGap + " instead.");
            newGap = fixedGap;
        }

        // B8: a minimum height above the world's maximum could never be met, so no spawn would ever be found. A value at or below the world's minimum is accepted on purpose, it turns the rule off for superflat and other low-ground worlds (decision D10).
        int newHeight = readInt(cfg, "spawn.minHeight", defMinHeight, false);
        if (newHeight > serverWorld.getMaxHeight()) {
            getLogger().warning("Setting spawn.minHeight (" + newHeight + ") is above the world's maximum height (" + serverWorld.getMaxHeight() + "), so no spawn could ever be found. Using the default " + defMinHeight + ".");
            newHeight = defMinHeight;
        }

        String newPerm = defBypassPerm;
        if (cfg.contains("protection.bypassPermission")) {
            final String rawPerm = cfg.getString("protection.bypassPermission", defBypassPerm);
            if (rawPerm == null || rawPerm.isBlank())
                getLogger().warning("Setting protection.bypassPermission is empty. Using the default \"" + defBypassPerm + "\".");
            else
                newPerm = rawPerm.trim();
        }

        // B8: the required lists (safe blocks and safe biomes) fall back to the default when nothing valid is left, because an empty list would make every spawn search fail. The deny list and the exempt biomes may be empty on purpose.
        final Set<Material> newSafeBlocks = readSet(cfg, "spawn.safeBlocks", RandomServerSpawn::lookupMaterial, "material", defSafeBlocks, false);
        final Set<Material> newUnsafeBlocks = readSet(cfg, "spawn.unsafeBlocks", RandomServerSpawn::lookupMaterial, "material", defUnsafeBlocks, true);
        final Set<Biome> newSafeBiomes = readSet(cfg, "spawn.safeBiomes", RandomServerSpawn::lookupBiome, "biome", defSafeBiomes, false);
        final Set<Biome> newRayExempt = readSet(cfg, "spawn.rayExemptBiomes", RandomServerSpawn::lookupBiome, "biome", defRayExempt, true);

        // B8: publish. This is the only place the live settings are written.
        maxTries = newTries;
        protRadius = newRadius;
        graceTicks = newGrace;
        minGap = newGap;
        minHeight = newHeight;
        bypassPerm = newPerm;
        safeBlocks = newSafeBlocks;
        unsafeBlocks = newUnsafeBlocks;
        safeBiomes = newSafeBiomes;
        rayExemptBiomes = newRayExempt;
        poolSize = newPool;
        takeWaitMs = newWait;

        getLogger().info("Settings loaded: maxTries=" + maxTries + ", minGap=" + minGap + ", protectionRadius=" + protRadius + ", minHeight=" + minHeight + ", graceTicks=" + graceTicks + ", safeBlocks=" + safeBlocks.size() + ", unsafeBlocks=" + unsafeBlocks.size() + ", safeBiomes=" + safeBiomes.size() + ", rayExemptBiomes=" + rayExemptBiomes.size() + ", poolSize=" + poolSize + ", takeWaitMs=" + takeWaitMs + ".");
    }

    // Reads one whole-number setting, or the default (with a warning) when it is present but not a whole number or not allowed
    // B8: new. A missing key returns the default silently. isInt is checked first because getInt would turn a text value or a decimal into the default with no warning at all.
    private int readInt(FileConfiguration cfg, String path, int def, boolean mustBePositive) {
        if (!cfg.contains(path))
            return def;

        if (!cfg.isInt(path)) {
            getLogger().warning("Setting " + path + " must be a whole number, but it is \"" + cfg.get(path) + "\". Using the default " + def + ".");
            return def;
        }

        final int value = cfg.getInt(path, def);
        if (mustBePositive && value <= 0) {
            getLogger().warning("Setting " + path + " must be greater than 0, but it is " + value + ". Using the default " + def + ".");
            return def;
        }
        return value;
    }

    // Reads one list setting into an unmodifiable set, dropping unknown names with one warning per distinct name
    // B8: new. A missing key returns the default silently. A value that is not a list is refused with a warning (getStringList would quietly turn it into an empty list). When no valid name is left and the list may not be empty, the default is used with a warning. The set keeps the order of the file.
    private <T> Set<T> readSet(FileConfiguration cfg, String path, Function<String, T> lookup, String what, Set<T> def, boolean allowEmpty) {
        if (!cfg.contains(path))
            return def;

        if (!cfg.isList(path)) {
            getLogger().warning("Setting " + path + " must be a list of " + what + " names. Using the default list.");
            return def;
        }

        final Set<T> found = new LinkedHashSet<>();
        final Set<String> badNames = new LinkedHashSet<>();
        for (String name : cfg.getStringList(path)) {
            final T item = lookup.apply(name);
            if (item != null)
                found.add(item);
            else if (badNames.add(name))
                getLogger().warning("Ignoring unknown " + what + " \"" + name + "\" in setting " + path + ".");
        }

        if (found.isEmpty() && !allowEmpty) {
            getLogger().warning("Setting " + path + " has no valid " + what + " names, so the spawn search could never succeed. Using the default list.");
            return def;
        }
        return Collections.unmodifiableSet(found);
    }

    // Turns a material name from config.yml into a Material, or null when it is not one
    // B8: new. matchMaterial accepts upper or lower case and an optional minecraft: prefix.
    private static Material lookupMaterial(String name) {
        if (name == null)
            return null;
        return Material.matchMaterial(name.trim());
    }

    // Turns a biome name from config.yml into a Biome through the registry, or null when it is not one
    // B8: new. Biome is not a plain enum on current Paper, so valueOf is not available. The name is lower-cased because registry keys are lower case (PLAINS and plains and minecraft:plains all work). An empty name is refused before the call because NamespacedKey.fromString throws for an empty string.
    // B8: this one method is the only place that touches the biome registry API, so if that call differs on Paper 26.2 only this method needs changing (real-server check).
    private static Biome lookupBiome(String name) {
        if (name == null)
            return null;

        final String key = name.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty())
            return null;

        final NamespacedKey namespacedKey = NamespacedKey.fromString(key);
        return namespacedKey == null ? null : Registry.BIOME.get(namespacedKey);
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        // S3: flush the queued saves, then close the connection pool (V5, and the "pool never closed" item of bug #14). onDisable used to be empty, so a save still queued when the server stopped could be lost and the Hikari pool was never closed.
        // S3: shutdown() blocks the main thread for up to 10 seconds in the worst case (a stuck database), which the plan accepts, and never throws. It is idempotent, so a second onDisable call is harmless.
        // S3: the null check covers a boot that failed before the database manager was built. S1 calls disablePlugin from inside onEnable when the database boot fails, and that runs this method too. In that case the manager exists, its writer is idle and its pool is either unopened (the pool itself failed to start) or open with nothing in use (a SQL failure during the load), and shutdown() closes either without error.
        // S3: databaseManager is deliberately not set back to null. A join that is still running on another thread can then reach queueInsert, which logs the row instead of causing a NullPointerException.
        // S3: when Task 11 adds the border guard and the spawn pool, borderGuard.stop() and then spawnPool.stop() go BEFORE this call, so no new save is queued after the flush starts.
        // S4: done. Guard first (cancels its refresh timer), then the pool (removes its chunk tickets, cancels its pause task, empties its queue), then the database flush. The guard and the pool are null when the boot failed before they were built.
        // S4: each stop is wrapped on its own so a failure in one can never skip the database flush below, which would lose queued saves. A failure is logged with its stack trace.
        if (borderGuard != null) {
            try {
                borderGuard.stop();
            } catch (RuntimeException e) {
                getLogger().log(Level.SEVERE, "RandomServerSpawn could not stop its border guard cleanly.", e);
            }
        }
        if (spawnPool != null) {
            try {
                spawnPool.stop();
            } catch (RuntimeException e) {
                getLogger().log(Level.SEVERE, "RandomServerSpawn could not stop its spawn pool cleanly.", e);
            }
        }
        if (databaseManager != null)
            databaseManager.shutdown();
    }
}
