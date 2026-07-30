package com.github.thymaker.randomServerSpawn;

import org.bukkit.Material;
import org.bukkit.block.BlockType;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Array;

public final class RandomServerSpawn extends JavaPlugin {

    // Debug mode for functions and commands
    // Default is false
    // TODO: Enable/Disable debug mode in a file
    boolean debugMode = true;

    // List of predefined materials that are safe
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    BlockType[] safeBlocks = {BlockType.GRASS_BLOCK};

    @Override
    public void onEnable() {
        // Plugin startup logic

        // TODO: Initialize event listeners, important variables, and any other needed resources
        getServer().getPluginManager().registerEvents(new RSS_PlayerJoinListener(), this);
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        // TODO: Save data and variables to a file
    }

    // TODO: Create event listener for when a player joins the server


    // TODO: Create event listener for when a player dies

    // TODO: Separate functions for plugin's main logic for easier debugging

    // TODO: Create a function using a switch statement passing a boolean and integer for debug text

    // TODO: Call each function separately in a step-by-step process to debug logic via commands

    // TODO: Separate functions into separate classes, one for debugging and another for the plugin's main logic

    // TODO: Create the following functions...

    // Takes in a list of determined safe blocks and a block to compare to and returns true or false if they are the same
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    public boolean isSafeBlock(BlockType foundBlock) {

        for (BlockType safeBlock : safeBlocks)
            return safeBlock == foundBlock;

        return false;
    }

    // Prints debug text based on use case, but only if debug mode is enabled
    // TODO: Add print statements for each use case
    public void returnDebugText(int useCase) {
        // Default value of text
        String debugText = "";

        if (debugMode) {
            switch (useCase) {
                case 1:
                    // TODO: Set debug text here
                    break;

            }
            System.out.println(debugText);
        }
    }
}
