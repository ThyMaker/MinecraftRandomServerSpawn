package com.github.thymaker.randomServerSpawn;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_Functions {

    // TODO: Separate functions for plugin's main logic for easier debugging

    // TODO: Call each function separately in a step-by-step process to debug logic via commands

    // TODO: Separate functions into separate classes, one for debugging and another for the plugin's main logic

    // Takes in a list of determined safe blocks and a block to compare to and returns true or false if they are the same
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    // TODO: Check if the block is not water-logged and is topsolid
    public boolean isSafeBlock(Material foundBlock) {

        for (Material safeBlock : safeBlocks)
            return safeBlock == foundBlock;

        return false;
    }

    // Prints debug text based on use case, but only if debug mode is enabled
    // TODO: Add print statements for each use case
    public void returnDebugText(String useCase) {
        // Default value of text
        String debugText = "";

        if (debugMode) {
            switch (useCase) {
                case "Case 1":
                    // TODO: Set debug text here
                    break;

            }
            System.out.println(debugText);
        }
    }

    // Generates random x and z coordinates within the world border
    public void generateXYSpawnCoords() {
        x = worldMinX + Math.random() * ((worldMaxX - worldMinX) + 1);
        z = worldMinZ + Math.random() * ((worldMaxZ - worldMinZ) + 1);
    }

    // Checks all blocks at the X and Z coords if they are safe to spawn, saving the highest possible block at the Y axis
    public void findSafeBlock() {
        // Variables for determining spawn
        boolean safeBlockFound = false;
        y = 63;
        double prevSafeYCoord = Integer.MIN_VALUE;

        do {
            if (isSafeBlock(serverWorld.getBlockAt((int) x, (int) y, (int) z).getType()) && y > prevSafeYCoord) {
                if (checkForAir()) {
                    prevSafeYCoord = y;

                    safeBlockFound = true;
                }
            }
            if (!safeBlockFound && y > 255) {
                y = 63;
                prevSafeYCoord = Integer.MIN_VALUE;

                generateXYSpawnCoords();
            } else if (y < 256)
                y++;
        } while (!safeBlockFound && prevSafeYCoord != Integer.MIN_VALUE);
    }

    // Returns true or false if the blocks above the coordinate are "safe" or not
    public boolean checkForAir() {
        safeBlockLocation.set(x, y, z);

        safeBlockLocationPlueOne.set(x, y+1, z);
        safeBlockLocationPlueTwo.set(x, y+2, z);

        return serverWorld.getBlockAt(safeBlockLocationPlueOne).getType() == Material.AIR && serverWorld.getBlockAt(safeBlockLocationPlueTwo).getType() == Material.AIR;
    }

    // TODO: Create the following functions...

    // TODO: Check if the biome or climate noise of the chosen coordinates can spawn players based off of the wiki

    // TODO: Store coordinates in database

    // TODO: Spawn the player at coordinates

    // TODO: Check if a player does not have a bed or respawn anchor

    // TODO: Check if the player's saved coordinates are still safe

    // TODO: If coordinates are not safe, find new ones

    // TODO: If coordinates are safe, respawn the player there or within the radius

    // TODO: Use block place and block destroy event listeners and check if a player is within a spawn coordinate and prevent them from building there

    // TODO: Separate functions and other events to individual files (i.e. a "functions" file, a "SQL manager" file, a "Main plugin" file, and a "Event Listener" file)
}
