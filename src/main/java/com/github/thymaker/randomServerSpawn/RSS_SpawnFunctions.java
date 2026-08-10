package com.github.thymaker.randomServerSpawn;

import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnFunctions {

    // TODO: Separate functions for plugin's main logic for easier debugging

    // TODO: Call each function separately in a step-by-step process to debug logic via commands

    // TODO: Separate functions into separate classes, one for debugging and another for the plugin's main logic

    // TODO: Store coordinates in database

    // TODO: Separate functions and other events to individual files (i.e. a "functions" file, a "SQL manager" file, a "Main plugin" file, and a "Event Listener" file)

    // TODO: Go through variable names and add better comments

    // TODO: Convert tasks to Asynchronous tasks when possible
    // EXAMPLE:
    // Bukkit.getScheduler().runTaskAsynchronously(this, () -> addPlayerData());


    // Generates random x and z coordinates within the world border
    public void generateXYSpawnCoords() {
        x = worldMinX + Math.random() * ((worldMaxX - worldMinX) + 1);
        z = worldMinZ + Math.random() * ((worldMaxZ - worldMinZ) + 1);
    }

    // Checks all blocks at the X and Z coords if they are safe to spawn, saving the highest possible block at the Y axis
    public void findOriginSpawn() {
        // Variables for determining spawn
        boolean safeBlockFound = false;
        y = 63;
        double prevSafeYCoord = Integer.MIN_VALUE;

        do {
            if (isSafeBlock() && isSafeBiome() && y > prevSafeYCoord) {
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
        } while (!safeBlockFound && prevSafeYCoord == Integer.MIN_VALUE);
    }

    // Takes in a list of determined safe blocks and a block to compare to and returns true or false if they are the same
    // TODO: Make the list of safe blocks a configurable file that can be passed in
    public boolean isSafeBlock() {

        foundBlock = serverWorld.getType((int) x, (int) y, (int) z);

        boolean isWaterLogged = false;
        Block foundBlockData = serverWorld.getBlockAt((int) x, (int) y, (int) z);

        if (foundBlockData.getBlockData() instanceof Waterlogged) {
            isWaterLogged = ((Waterlogged) foundBlockData.getBlockData()).isWaterlogged();
        }

        for (Material safeBlock : safeBlocks)
            if (foundBlock == safeBlock && !isWaterLogged)
                return true;

        return false;
    }

    // Takes in a list of determined safe biomes and a block's biome to compare to and returns true or false if they are the same
    // TODO: Make the list of safe biomes a configurable file that can be passed in
    public boolean isSafeBiome() {

        foundBiome = serverWorld.getBiome((int) x, (int) y, (int) z);

        for (Biome safeBiome : safeBiomes)
            if (foundBiome == safeBiome)
                return true;

        return false;
    }

    // Returns true or false if the blocks above the coordinate are "safe" or not
    public boolean checkForAir() {
        safeBlockLocation.set(x, y, z);

        safeBlockLocationPlueOne.set(x, y + 1, z);
        safeBlockLocationPlueTwo.set(x, y + 2, z);

        return serverWorld.getBlockAt(safeBlockLocationPlueOne).getType() == Material.AIR && serverWorld.getBlockAt(safeBlockLocationPlueTwo).getType() == Material.AIR;
    }

    // Checks if the player's saved coordinates are still safe. If coordinates are not safe, find new ones moving towards world spawn
    // NOTE: Logic will be replaced by spawn protection
    public void resetSpawn() {
        if (!isSafeBiome() && !isSafeBlock()) {
            boolean safeBlockFound = false;
            y = 63;
            double prevSafeYCoord = Integer.MIN_VALUE;

            do {
                if (isSafeBlock() && isSafeBiome() && y > prevSafeYCoord) {
                    if (checkForAir()) {
                        prevSafeYCoord = y;

                        safeBlockFound = true;
                    }
                }
                if (!safeBlockFound && y > 255) {
                    y = 63;
                    prevSafeYCoord = Integer.MIN_VALUE;

                    moveTowardsWorldSpawn();
                } else if (y < 256)
                    y++;
            } while (!safeBlockFound && prevSafeYCoord == Integer.MIN_VALUE);
        }
    }

    // NOTE: Logic will be replaced by spawn protection
    public void moveTowardsWorldSpawn() {
        if (x > serverWorld.getSpawnLocation().getX())
            x--;
        else
            x++;
        if (z > serverWorld.getSpawnLocation().getZ())
            z--;
        else
            z++;
    }

    // Sets the player's spawn to a location and then teleports them there
    // NOTE: Logic will be replaced by spawn protection
    public void respawnPlayer() {
        //player.setRespawnLocation(safeBlockLocation);
        //player.teleportAsync(safeBlockLocation);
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
}
