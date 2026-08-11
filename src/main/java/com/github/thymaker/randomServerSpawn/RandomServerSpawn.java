package com.github.thymaker.randomServerSpawn;

import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.UUID;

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
    // Defaults to server spawn
    public static double x;
    public static double y;
    public static double z;

    // Stored values for a "safe" block's location
    public static Location safeBlockLocation;
    public static Location safeBlockLocationPlueOne;
    public static Location safeBlockLocationPlueTwo;

    // Debug mode for functions and commands
    // Default is false
    // TODO: Enable/Disable debug mode in a file
    public static boolean debugMode = true;    // Variable for saving the block found at a coordinate

    // List of predefined materials that are safe
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    public static Material[] safeBlocks = {Material.GRASS_BLOCK};
    public static Material foundBlock;

    // List of predefined biomes that are safe
    // TODO: Make the list of safe biomes a configurable file that can be passed in
    public static Biome[] safeBiomes = {Biome.PLAINS, Biome.FOREST, Biome.DARK_FOREST, Biome.TAIGA, Biome.JUNGLE, Biome.SAVANNA};

    // Variable for saving the biome found at a coordinate
    public static Biome foundBiome;

    public static UUID playerID;

    // Variables of classes
    public static RSS_SpawnFunctions functions = new RSS_SpawnFunctions();
    public static RSS_SpawnControlListeners listeners = new RSS_SpawnControlListeners();
    public static RSS_DatabaseManager databaseManager;

    public static ArrayList<RSS_DatabaseManager.PlayerData> playerDataList;

    // Datasource for MySql
    // TODO: Rename variable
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

        serverWorld = Bukkit.getWorlds().getFirst();

        worldRadius = serverWorld.getWorldBorder().getSize() / 2;
        worldMinX = serverWorld.getWorldBorder().getCenter().getX() - worldRadius;
        worldMaxX = serverWorld.getWorldBorder().getCenter().getX() + worldRadius;
        worldMinZ = serverWorld.getWorldBorder().getCenter().getZ() - worldRadius;
        worldMaxZ = serverWorld.getWorldBorder().getCenter().getZ() + worldRadius;

        // Variables for X, Y, and X, coords
        // Defaults to server spawn
        x = serverWorld.getSpawnLocation().getX();
        y = serverWorld.getSpawnLocation().getY();
        z = serverWorld.getSpawnLocation().getZ();

        // Stored values for a "safe" block's location
        safeBlockLocation = new Location(serverWorld, x, y, z);
        safeBlockLocationPlueOne = new Location(serverWorld, x, y + 1, z);
        safeBlockLocationPlueTwo = new Location(serverWorld, x, y + 2, z);

        foundBlock = serverWorld.getType((int) x, (int) y, (int) z);

        // Variable for saving the biome found at a coordinate
        foundBiome = serverWorld.getBiome((int) x, (int) y, (int) z);

        databaseManager = new RSS_DatabaseManager(this.playerDataSource, getLogger());

        databaseManager.createPlayerTables();

        // TODO: Player death listener

        playerDataList = new ArrayList<>();

        databaseManager.getPlayerData();

        // TODO: Initialize event listeners, important variables, and any other needed resources
        // Player Spawn listener
        getServer().getPluginManager().registerEvents(new RSS_SpawnControlListeners(), this);
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        // TODO: Save data and variables to a file if needed
    }
}

