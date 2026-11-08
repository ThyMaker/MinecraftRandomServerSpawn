package com.github.thymaker.randomServerSpawn;

import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;

public final class RandomServerSpawn extends JavaPlugin {

    // Global variables

    // Map of every saved spawn, keyed by player UUID, loaded from and mirrored to the player.db file
    public static final ConcurrentHashMap<UUID, RSS_DatabaseManager.PlayerData> spawnMap = new ConcurrentHashMap<>();

    // Default value of every setting. Used before loadSettings runs, when config.yml is missing a key, and when a value is invalid
    private static final int defMinGap = 64;
    private static final int defMaxTries = 25;
    private static final int defProtRadius = 16;
    private static final int defGraceTicks = 200;
    private static final int defMinHeight = 63;

    // Defaults of the two pool settings
    private static final int defPoolSize = 2;
    private static final int defTakeWaitMs = 5000;
    private static final String defBypassPerm = "randomserverspawn.bypass";
    private static final Set<Material> defSafeBlocks = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Material.GRASS_BLOCK)));
    private static final Set<Material> defUnsafeBlocks = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Material.FIRE, Material.SOUL_FIRE, Material.SWEET_BERRY_BUSH, Material.COBWEB, Material.POWDER_SNOW, Material.WITHER_ROSE, Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY)));
    private static final Set<Biome> defSafeBiomes = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Biome.PLAINS, Biome.FOREST, Biome.DARK_FOREST, Biome.TAIGA, Biome.JUNGLE, Biome.SAVANNA)));
    private static final Set<Biome> defRayExempt = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(Biome.FOREST, Biome.DARK_FOREST, Biome.JUNGLE, Biome.TAIGA)));

    // World variables for accessing coordinates
    public static World serverWorld;

    // The id of the overworld as text, set once in onEnable and read by the database code
    public static volatile String worldKey;

    // Live settings, read from config.yml
    public static volatile int minGap = defMinGap;

    // The most attempts one spawn search makes
    public static volatile int maxTries = defMaxTries;

    // The half-width of a protected zone
    public static volatile int protRadius = defProtRadius;

    // How long a rescued player is shielded from world border damage
    public static volatile int graceTicks = defGraceTicks;

    // The lowest y a spawn's ground block may have
    public static volatile int minHeight = defMinHeight;

    // The permission that lets a player ignore spawn protection and the border rescue
    public static volatile String bypassPerm = defBypassPerm;

    // List of predefined materials that are safe
    public static volatile Set<Material> safeBlocks = defSafeBlocks;

    // List of predefined biomes that are safe
    public static volatile Set<Biome> safeBiomes = defSafeBiomes;

    // Blocks that must not be in the two cells a player occupies at a spawn (feet and head), even though a player can walk into them
    public static volatile Set<Material> unsafeBlocks = defUnsafeBlocks;

    //Biomes where the walk-out exit check is skipped because they are tree-dense
    public static volatile Set<Biome> rayExemptBiomes = defRayExempt;

    // How many ready spawns the pool keeps in stock
    public static volatile int poolSize = defPoolSize;

    // The longest a login waits for a ready spawn
    public static volatile int takeWaitMs = defTakeWaitMs;

    // Variables of classes
    public static RSS_SpawnFunctions functions = new RSS_SpawnFunctions();
    public static RSS_DatabaseManager databaseManager;

    // Border snapshot holder and the spawn pool
    public static volatile RSS_BorderGuard borderGuard;
    public static volatile RSS_SpawnPool spawnPool;
    public RSS_SpawnControlListeners listeners = new RSS_SpawnControlListeners(this);

    // Datasource for SQLite
    public HikariDataSource playerDataSource = new HikariDataSource();

    // Turns a material name from config.yml into a Material, or null when it is not one
    private static Material lookupMaterial(String name) {
        if (name == null)
            return null;
        return Material.matchMaterial(name.trim());
    }

    // Turns a biome name from config.yml into a Biome through the registry, or null when it is not one
    private static Biome lookupBiome(String name) {
        if (name == null)
            return null;

        final String key = name.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty())
            return null;

        final NamespacedKey namespacedKey = NamespacedKey.fromString(key);
        return namespacedKey == null ? null : Registry.BIOME.get(namespacedKey);
    }

    @Override
    public void onLoad() {
        // Creates db file
        getDataFolder().mkdirs();

        this.playerDataSource.setJdbcUrl("jdbc:sqlite:" + new File(getDataFolder(), "player.db").getAbsolutePath());

        this.playerDataSource.setDriverClassName("org.sqlite.JDBC");

        this.playerDataSource.setMaximumPoolSize(1);
    }

    @Override
    public void onEnable() {
        // Plugin startup logic

        // Set default values of global variables using data from the loaded world

        // Stores the value of the overworld
        serverWorld = Bukkit.getWorlds().getFirst();

        // Writes the shipped config.yml into the plugin folder on the first start and never overwrites an existing file. loadSettings then reads it.
        saveDefaultConfig();
        loadSettings();

        // Cache the world id
        worldKey = serverWorld.getUID().toString();

        // Creates the database manager
        databaseManager = new RSS_DatabaseManager(this.playerDataSource, getLogger());

        // Empty the map on every enable
        spawnMap.clear();


        try {
            databaseManager.createPlayerTables();
            databaseManager.getPlayerData();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "RandomServerSpawn could not load its spawn database, so the plugin is being disabled. Saved spawns were NOT changed. Fix the problem (see the exception below) and restart.", e);

            spawnMap.clear();

            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // S4: The border guard and the spawn pool
        borderGuard = new RSS_BorderGuard(this, functions);
        spawnPool = new RSS_SpawnPool(this, functions, borderGuard::snap);
        borderGuard.attach(spawnPool);
        borderGuard.start();
        spawnPool.start();

        // Player Spawn listener
        getServer().getPluginManager().registerEvents(listeners, this);

        getServer().getPluginManager().registerEvents(borderGuard, this);
    }

    // Reads every setting from config.yml into the static fields, with a warning and the default for anything invalid
    private void loadSettings() {
        final FileConfiguration cfg = getConfig();

        final int newTries = readInt(cfg, "spawn.maxTries", defMaxTries, true);
        final int newRadius = readInt(cfg, "protection.radius", defProtRadius, true);
        final int newGrace = readInt(cfg, "rescue.graceTicks", defGraceTicks, true);

        // The two pool settings
        final int newPool = readInt(cfg, "spawn.poolSize", defPoolSize, true);
        final int newWait = readInt(cfg, "spawn.takeWaitMs", defTakeWaitMs, true);

        // Protected zones may not overlap
        int newGap = readInt(cfg, "spawn.minGap", defMinGap, true);
        if (newGap < newRadius) {
            final int fixedGap = Math.max(defMinGap, newRadius);
            getLogger().warning("Setting spawn.minGap (" + newGap + ") is smaller than protection.radius (" + newRadius + "), so two protected zones could overlap. Using " + fixedGap + " instead.");
            newGap = fixedGap;
        }

        int newHeight = readInt(cfg, "spawn.minHeight", defMinHeight, false);
        if (newHeight > serverWorld.getMaxHeight()) {
            getLogger().warning("Setting spawn.minHeight (" + newHeight + ") is above the world's maximum height (" + serverWorld.getMaxHeight() + "), so no spawn could ever be found. Using the default " + defMinHeight + ".");
            newHeight = defMinHeight;
        }

        String newPerm = defBypassPerm;
        if (cfg.contains("protection.bypassPermission")) {
            final String rawPerm = cfg.getString("protection.bypassPermission", defBypassPerm);
            if (rawPerm == null || rawPerm.isBlank())
                getLogger().warning("Setting protection.bypassPermission is empty. Using the default \"" + defBypassPerm + "\".");
            else
                newPerm = rawPerm.trim();
        }

        // The required lists fall back to the default when nothing valid is left
        final Set<Material> newSafeBlocks = readSet(cfg, "spawn.safeBlocks", RandomServerSpawn::lookupMaterial, "material", defSafeBlocks, false);
        final Set<Material> newUnsafeBlocks = readSet(cfg, "spawn.unsafeBlocks", RandomServerSpawn::lookupMaterial, "material", defUnsafeBlocks, true);
        final Set<Biome> newSafeBiomes = readSet(cfg, "spawn.safeBiomes", RandomServerSpawn::lookupBiome, "biome", defSafeBiomes, false);
        final Set<Biome> newRayExempt = readSet(cfg, "spawn.rayExemptBiomes", RandomServerSpawn::lookupBiome, "biome", defRayExempt, true);

        // Write live settings
        maxTries = newTries;
        protRadius = newRadius;
        graceTicks = newGrace;
        minGap = newGap;
        minHeight = newHeight;
        bypassPerm = newPerm;
        safeBlocks = newSafeBlocks;
        unsafeBlocks = newUnsafeBlocks;
        safeBiomes = newSafeBiomes;
        rayExemptBiomes = newRayExempt;
        poolSize = newPool;
        takeWaitMs = newWait;

        getLogger().info("Settings loaded: maxTries=" + maxTries + ", minGap=" + minGap + ", protectionRadius=" + protRadius + ", minHeight=" + minHeight + ", graceTicks=" + graceTicks + ", safeBlocks=" + safeBlocks.size() + ", unsafeBlocks=" + unsafeBlocks.size() + ", safeBiomes=" + safeBiomes.size() + ", rayExemptBiomes=" + rayExemptBiomes.size() + ", poolSize=" + poolSize + ", takeWaitMs=" + takeWaitMs + ".");
    }

    // Reads one whole-number setting
    private int readInt(FileConfiguration cfg, String path, int def, boolean mustBePositive) {
        if (!cfg.contains(path))
            return def;

        if (!cfg.isInt(path)) {
            getLogger().warning("Setting " + path + " must be a whole number, but it is \"" + cfg.get(path) + "\". Using the default " + def + ".");
            return def;
        }

        final int value = cfg.getInt(path, def);
        if (mustBePositive && value <= 0) {
            getLogger().warning("Setting " + path + " must be greater than 0, but it is " + value + ". Using the default " + def + ".");
            return def;
        }
        return value;
    }

    // Reads one list setting into an unmodifiable set, dropping unknown names with one warning per distinct name
    private <T> Set<T> readSet(FileConfiguration cfg, String path, Function<String, T> lookup, String what, Set<T> def, boolean allowEmpty) {
        if (!cfg.contains(path))
            return def;

        if (!cfg.isList(path)) {
            getLogger().warning("Setting " + path + " must be a list of " + what + " names. Using the default list.");
            return def;
        }

        final Set<T> found = new LinkedHashSet<>();
        final Set<String> badNames = new LinkedHashSet<>();
        for (String name : cfg.getStringList(path)) {
            final T item = lookup.apply(name);
            if (item != null)
                found.add(item);
            else if (badNames.add(name))
                getLogger().warning("Ignoring unknown " + what + " \"" + name + "\" in setting " + path + ".");
        }

        if (found.isEmpty() && !allowEmpty) {
            getLogger().warning("Setting " + path + " has no valid " + what + " names, so the spawn search could never succeed. Using the default list.");
            return def;
        }
        return Collections.unmodifiableSet(found);
    }

    @Override
    public void onDisable() {
        // Plugin shutdown logic

        if (borderGuard != null) {
            try {
                borderGuard.stop();
            } catch (RuntimeException e) {
                getLogger().log(Level.SEVERE, "RandomServerSpawn could not stop its border guard cleanly.", e);
            }
        }
        if (spawnPool != null) {
            try {
                spawnPool.stop();
            } catch (RuntimeException e) {
                getLogger().log(Level.SEVERE, "RandomServerSpawn could not stop its spawn pool cleanly.", e);
            }
        }
        if (databaseManager != null)
            databaseManager.shutdown();
    }
}
