package com.github.thymaker.randomServerSpawn;

import org.bukkit.plugin.java.JavaPlugin;

public final class RandomServerSpawn extends JavaPlugin {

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
