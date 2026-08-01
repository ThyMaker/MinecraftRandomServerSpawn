package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.BlockType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class RandomServerSpawn extends JavaPlugin {

    // Global variables

    // World variables for accessing coordinates
    // NOTE: Might need to set variables when server is loaded, here might not work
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


    // Debug mode for functions and commands
    // Default is false
    // TODO: Enable/Disable debug mode in a file
    public static boolean debugMode = true;

    // List of predefined materials that are safe
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    public static BlockType[] safeBlocks = {BlockType.GRASS_BLOCK};

    // Player variable for accessing current player
    public static Player player;

    @Override
    public void onEnable() {
        // Plugin startup logic

        // TODO: Initialize event listeners, important variables, and any other needed resources
        // Player Spawn listener
        getServer().getPluginManager().registerEvents(new RSS_SpawnControlListener(), this);

        // TODO: Player death listener
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        // TODO: Save data and variables to a file if needed
    }
}
