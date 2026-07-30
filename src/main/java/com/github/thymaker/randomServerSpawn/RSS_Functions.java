package com.github.thymaker.randomServerSpawn;

import org.bukkit.block.BlockType;

public class RSS_Functions {

    // Debug mode for functions and commands
    // Default is false
    // TODO: Enable/Disable debug mode in a file
    boolean debugMode = true;

    // List of predefined materials that are safe
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    BlockType[] safeBlocks = {BlockType.GRASS_BLOCK};

    // TODO: Separate functions for plugin's main logic for easier debugging

    // TODO: Create a function using a switch statement passing a boolean and integer for debug text

    // TODO: Call each function separately in a step-by-step process to debug logic via commands

    // TODO: Separate functions into separate classes, one for debugging and another for the plugin's main logic

    // Takes in a list of determined safe blocks and a block to compare to and returns true or false if they are the same
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    // TODO: Check if the block is not water-logged and is topsolid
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

    // TODO: Create the following functions...

    // TODO: Create a function that generates random x and z coordinates within the world border

    // TODO: Create a function that starts at sea level y coordinate (63) and ends at the maximum build height (256), breaking out when a "safe" block is found at the maximum possible height

    // TODO: Check if there is a "safe" space above the "safe" block

    // TODO: Check if the biome or climate noise of the chosen coordinates can spawn players based off of the wiki

    // TODO: Store coordinates in database

    // TODO: Spawn the player at coordinates

    // TODO: Check if a player does not have a bed or respawn anchor

    // TODO: Check if the player's saved coordinates are still safe

    // TODO: If coordinates are not safe, find new ones

    // TODO: If coordinates are safe, respawn the player there or within the radius

    // TODO: Separate functions and other events to individual files (i.e. a "functions" file, a "SQL manager" file, a "Main plugin" file, and a "Event Listener" file)
}
