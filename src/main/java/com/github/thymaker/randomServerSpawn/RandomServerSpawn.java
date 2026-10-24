package com.github.thymaker.randomServerSpawn;

import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
// S1: Level is used to log the full exception (with its stack trace) when the database boot fails.
import java.util.logging.Level;

public final class RandomServerSpawn extends JavaPlugin {

    // Global variables

    // World variables for accessing coordinates
    public static World serverWorld;

    // B5: deleted worldRadius, worldMinX, worldMaxX, worldMinZ and worldMaxZ (decision D4). They were computed once in onEnable, so a border resized later was never followed. The search now reads the live border on every attempt (RSS_SpawnFunctions.liveBorder).

    // B3: deleted the shared scratch statics x, y, z, safeBlockLocation, safeBlockLocationPlueOne, safeBlockLocationPlueTwo, foundBlock, foundBiome and playerID (bug #3). Every search and every async save wrote and read them, so two new players joining in the same tick could overwrite each other's coordinates and id: the first player was never saved (confirmed in the review simulation) and, if two join handlers ever overlap, a search could walk another player's column. The search now keeps its values in local variables and returns them, and the save receives its own PlayerData (see RSS_SpawnFunctions and RSS_DatabaseManager).
    // B3: the import of org.bukkit.Location was removed with them because nothing else in this file uses it.

    // List of predefined materials that are safe
    public static Material[] safeBlocks = {Material.GRASS_BLOCK};

    // List of predefined biomes that are safe
    public static Biome[] safeBiomes = {Biome.PLAINS, Biome.FOREST, Biome.DARK_FOREST, Biome.TAIGA, Biome.JUNGLE, Biome.SAVANNA};

    // Blocks that must not be in the two cells a player occupies at a spawn (feet and head), even though a player can walk into them
    // B5: new (decision D6). The cells must be passable, but fire, soul fire, sweet berry bushes, cobwebs, powder snow, wither roses and the portal blocks are all passable and all still hurt, trap or teleport the player. B8 moves this list into config.yml. It is an immutable set, so it is safe to read from any thread.
    public static final Set<Material> unsafeBlocks = Set.of(Material.FIRE, Material.SOUL_FIRE, Material.SWEET_BERRY_BUSH, Material.COBWEB, Material.POWDER_SNOW, Material.WITHER_ROSE, Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY);

    // The lowest y a spawn's ground block may have
    // B5: new (decision D10 part 1). 63 is the floor the old search already had (it scanned upward from y=63), so this keeps that floor now that the surface is read directly. It rejects river banks and the floors of pits and ravines cut below sea level. B8 turns it into the spawn.minHeight setting, and a value at or below the world's minimum height turns the rule off (superflat worlds). It is not final on purpose, because B8 assigns it when settings load.
    public static int minHeight = 63;

    // Variables of classes
    public static RSS_SpawnFunctions functions = new RSS_SpawnFunctions();
    public RSS_SpawnControlListeners listeners = new RSS_SpawnControlListeners(this);
    public static RSS_DatabaseManager databaseManager;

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
        this.playerDataSource.setJdbcUrl("JDBC:sqlite:" + new File(getDataFolder(), "player.db"));
    }

    @Override
    public void onEnable() {
        // Plugin startup logic

        // Set default values of global variables using data from the loaded world

        // Stores the value of the overworld
        serverWorld = Bukkit.getWorlds().getFirst();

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

        // Player Spawn listener
        // S1: registered synchronously and last, so every event after onEnable sees a fully loaded map (V4). It registers the existing 'listeners' field. The old code built a second 'new RSS_SpawnControlListeners(this)' here and left the field unused (bug #22), so there were two instances and only the second was ever active.
        getServer().getPluginManager().registerEvents(listeners, this);
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        // S3: flush the queued saves, then close the connection pool (V5, and the "pool never closed" item of bug #14). onDisable used to be empty, so a save still queued when the server stopped could be lost and the Hikari pool was never closed.
        // S3: shutdown() blocks the main thread for up to 10 seconds in the worst case (a stuck database), which the plan accepts, and never throws. It is idempotent, so a second onDisable call is harmless.
        // S3: the null check covers a boot that failed before the database manager was built. S1 calls disablePlugin from inside onEnable when the database boot fails, and that runs this method too. In that case the manager exists, its writer is idle and its pool is either unopened (the pool itself failed to start) or open with nothing in use (a SQL failure during the load), and shutdown() closes either without error.
        // S3: databaseManager is deliberately not set back to null. A join that is still running on another thread can then reach queueInsert, which logs the row instead of causing a NullPointerException.
        // S3: when Task 11 adds the border guard and the spawn pool, borderGuard.stop() and then spawnPool.stop() go BEFORE this call, so no new save is queued after the flush starts.
        if (databaseManager != null)
            databaseManager.shutdown();
    }
}
