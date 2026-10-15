package com.github.thymaker.randomServerSpawn;

import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class RandomServerSpawn extends JavaPlugin {

    // Global variables

    // World variables for accessing coordinates
    public static World serverWorld;
    public static double worldRadius;
    public static double worldMinX;
    public static double worldMaxX;
    public static double worldMinZ;
    public static double worldMaxZ;

    // Variables for X, Y, and X, coords
    public static double x;
    public static double y;
    public static double z;

    // Stored values for a "safe" block's location
    public static Location safeBlockLocation;
    public static Location safeBlockLocationPlueOne;
    public static Location safeBlockLocationPlueTwo;

    // List of predefined materials that are safe
    public static Material[] safeBlocks = {Material.GRASS_BLOCK};

    // Variable for saving the block found at a coordinate
    public static Material foundBlock;

    // List of predefined biomes that are safe
    public static Biome[] safeBiomes = {Biome.PLAINS, Biome.FOREST, Biome.DARK_FOREST, Biome.TAIGA, Biome.JUNGLE, Biome.SAVANNA};

    // Variable for saving the biome found at a coordinate
    public static Biome foundBiome;

    // Unique Player ID variable
    public static UUID playerID;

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

        // Stores values of the world's border
        worldRadius = serverWorld.getWorldBorder().getSize() / 2;
        worldMinX = serverWorld.getWorldBorder().getCenter().getX() - worldRadius;
        worldMaxX = serverWorld.getWorldBorder().getCenter().getX() + worldRadius;
        worldMinZ = serverWorld.getWorldBorder().getCenter().getZ() - worldRadius;
        worldMaxZ = serverWorld.getWorldBorder().getCenter().getZ() + worldRadius;

        // Defaults to server spawn
        x = serverWorld.getSpawnLocation().getX();
        y = serverWorld.getSpawnLocation().getY();
        z = serverWorld.getSpawnLocation().getZ();

        // Stored values for a "safe" block's location
        safeBlockLocation = new Location(serverWorld, x, y, z);
        safeBlockLocationPlueOne = new Location(serverWorld, x, y + 1, z);
        safeBlockLocationPlueTwo = new Location(serverWorld, x, y + 2, z);

        // Defaults to the world spawn's block
        foundBlock = serverWorld.getType((int) x, (int) y, (int) z);

        // Variable for saving the biome found at a coordinate
        foundBiome = serverWorld.getBiome((int) x, (int) y, (int) z);

        // Creates database file
        databaseManager = new RSS_DatabaseManager(this.playerDataSource, getLogger());
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> databaseManager.createPlayerTables());

        // B2: empty the map on every enable. The old code reset the list by assigning a new ArrayList here; the map is final now, so clear() keeps that behaviour and stops entries left from an earlier enable of the same loaded class (for example a disable followed by an enable) from lingering.
        spawnMap.clear();

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> databaseManager.getPlayerData());

        // Player Spawn listener
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> getServer().getPluginManager().registerEvents(new RSS_SpawnControlListeners(this), this));
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

    }
}
