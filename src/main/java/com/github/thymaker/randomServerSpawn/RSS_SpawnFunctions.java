package com.github.thymaker.randomServerSpawn;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_SpawnFunctions {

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

                    if (isNotExistingSpawn())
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

    // Returns true or false if spawn that was found exists to another player or not
    public boolean isNotExistingSpawn() {
        // B2: read the concurrent spawnMap (bug #4) instead of the plain list. This runs on the async login thread while other threads add entries, which a fail-fast ArrayList iterator could not survive. x(), y() and z() are the record accessors of the saved block.
        for (RSS_DatabaseManager.PlayerData playerCoords : spawnMap.values()) {
            Location spawnLocation = new Location(serverWorld, playerCoords.x(), playerCoords.y(), playerCoords.z());
            Location blockLocation = new Location(serverWorld, x, y, z);

            int spawnProtectionRadius = 16;

            if (blockLocation.getWorld() != spawnLocation.getWorld())
                continue;

            if (blockLocation.getX() < spawnLocation.getX() + spawnProtectionRadius && blockLocation.getX() > spawnLocation.getX() - spawnProtectionRadius && blockLocation.getY() < spawnLocation.getY() + spawnProtectionRadius && blockLocation.getY() > spawnLocation.getY() - spawnProtectionRadius && blockLocation.getZ() < spawnLocation.getZ() + spawnProtectionRadius && blockLocation.getZ() > spawnLocation.getZ() - spawnProtectionRadius)
                return false;

        }
        return true;
    }

    // Builds the Location a player is placed at for a saved spawn: on first join, on every respawn without a bed or anchor, and after a restart
    // B2: one shared builder, so a spawn is the same block centre everywhere. x and z get +0.5 because the saved ints are block corners, and a player standing on a corner overlaps two columns. y is the saved y plus 1, exactly as the old call sites computed it (the meaning of the saved y changes in B5, not here).
    // B2: it returns a new Location on every call, so nothing else holds a reference that another thread could change with set().
    public Location toLocation(RSS_DatabaseManager.PlayerData d) {
        return new Location(serverWorld, d.x() + 0.5, d.y() + 1, d.z() + 0.5);
    }
}
