package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;

public final class RandomServerSpawn extends JavaPlugin {

    // Global variables

    // World variables for accessing coordinates
    // NOTE: Might need to set variables when server is loaded, might not work here
    public static World serverWorld = Bukkit.getWorlds().getFirst();
    public static double worldRadius = serverWorld.getWorldBorder().getSize() / 2;
    public static double worldMinX = serverWorld.getWorldBorder().getCenter().getX() - worldRadius;
    public static double worldMaxX = serverWorld.getWorldBorder().getCenter().getX() + worldRadius;
    public static double worldMinZ = serverWorld.getWorldBorder().getCenter().getZ() - worldRadius;
    public static double worldMaxZ = serverWorld.getWorldBorder().getCenter().getZ() + worldRadius;

    // Variables for X, Y, and X, coords
    // Defaults to server spawn
    public static double x = serverWorld.getSpawnLocation().getX();
    public static double y = serverWorld.getSpawnLocation().getY();
    public static double z = serverWorld.getSpawnLocation().getZ();

    // Stored values for a "safe" block's location
    public static Location safeBlockLocation = new Location(serverWorld, x, y, z);
    public static Location safeBlockLocationPlueOne = new Location(serverWorld, x, y+1, z);
    public static Location safeBlockLocationPlueTwo = new Location(serverWorld, x, y+2, z);

    // Variable for saving the block found at a coordinate
    public static Material foundBlock = foundBlock = serverWorld.getType((int) x, (int) y, (int) z);


    // Debug mode for functions and commands
    // Default is false
    // TODO: Enable/Disable debug mode in a file
    public static boolean debugMode = true;

    // List of predefined materials that are safe
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    public static Material[] safeBlocks = {Material.GRASS_BLOCK};

    // List of predefined biomes that are safe
    // TODO: Make the list of safe biomes a configurable file that can be passed in
    public static Biome[] safeBiomes = {Biome.PLAINS, Biome.FOREST, Biome.DARK_FOREST, Biome.TAIGA, Biome.JUNGLE, Biome.SAVANNA};

    // Variable for saving the biome found at a coordinate
    public static Biome foundBiome = serverWorld.getBiome((int)x, (int)y, (int)z);

    // Player variables for accessing current player
    public static Player player;
    public static List<Player> players = serverWorld.getPlayers();

    // Variables of classes
    public static RSS_Functions functions = new RSS_Functions();
    public static RSS_SpawnControlListeners listeners = new RSS_SpawnControlListeners();
    public static RSS_DatabaseManager databaseManager = new RSS_DatabaseManager();

    @Override
    public void onEnable() {
        // Plugin startup logic

        // TODO: Initialize event listeners, important variables, and any other needed resources
        // Player Spawn listener
        getServer().getPluginManager().registerEvents(new RSS_SpawnControlListeners(), this);

        // TODO: Player death listener
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        // TODO: Save data and variables to a file if needed
    }
}
