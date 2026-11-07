package com.github.thymaker.randomServerSpawn;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.spawnMap;
import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.worldKey;

public class RSS_DatabaseManager {

    // The longest shutdown() waits for the queued saves to finish before it gives up on them, in seconds
    private static final long flushWaitSec = 10;

    // The thread that performs every insert into the db file
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        final Thread writerThread = new Thread(task, "RSS-DB");
        writerThread.setDaemon(true);
        return writerThread;
    });

    // Set to true by the first shutdown() call so that any later call does nothing
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    // Variables used to read and write data to the db file
    public DataSource dataSource;
    public Logger logger;

    public RSS_DatabaseManager(DataSource dataSource, Logger logger) {
        this.dataSource = dataSource;
        this.logger = logger;
    }

    // Reads an int column and returns null when the SQL value is NULL
    private static Integer readInt(ResultSet resultSet, String column) throws SQLException {
        final int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : Integer.valueOf(value);
    }

    // Turns the stored text into a UUID, or null when it is not a well-formed UUID
    private static UUID parseUuid(String text) {
        if (text == null)
            return null;
        try {
            final UUID parsed = UUID.fromString(text);
            return parsed.toString().equalsIgnoreCase(text) ? parsed : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // The text logged for a row that cannot be loaded
    private static String rowText(String uuidText, String worldText, Integer rowX, Integer rowY, Integer rowZ) {
        return "RandomServerSpawn skipped an unreadable row in player.db: uuid=" + uuidText + " world=" + worldText + " x=" + rowX + " y=" + rowY + " z=" + rowZ;
    }

    // Create the tables in the db file
    public void createPlayerTables() throws SQLException {
        final String sql = "CREATE TABLE IF NOT EXISTS players (uuid TEXT PRIMARY KEY, world TEXT NOT NULL, x INT NOT NULL, y INT NOT NULL, z INT NOT NULL);";

        try (final Connection connection = this.getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.execute();
        }
    }

    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    // Queues one insert on the RSS-DB writer thread and returns at once
    public void queueInsert(PlayerData d) {
        if (d == null) {
            logger.warning("Skipped queueing a spawn save because the entry is null.");
            return;
        }

        try {
            writer.execute(new SaveTask(d));
        } catch (RejectedExecutionException e) {
            // S3: execute() throws this once shutdown() has been called (the server is stopping or the plugin was disabled). A join handler calls this method while it holds the registration lock, so the exception must never reach it. The spawn stays in memory, but memory is about to be lost, so the row text is logged at SEVERE for an admin to restore by hand. No stack trace is logged on purpose, because this is an expected condition at shutdown and not a bug.
            logger.severe("RandomServerSpawn tried to save a spawn after its database writer was shut down (the server is stopping or the plugin was disabled), so it was not saved. " + failText(d));
        }
    }

    // Stops the writer after it has saved everything already queued, then closes the connection pool
    public void shutdown() {
        if (!stopped.compareAndSet(false, true))
            return;

        boolean wasInterrupted = false;
        boolean finished = false;

        writer.shutdown();
        try {
            finished = writer.awaitTermination(flushWaitSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            wasInterrupted = true;
        }

        if (!finished) {
            final List<Runnable> dropped = writer.shutdownNow();
            logger.severe("RandomServerSpawn could not finish saving spawns before shutdown (limit " + flushWaitSec + " seconds, or the shutdown was interrupted). " + dropped.size() + " queued save(s) never started and are lost, and a save that was running was interrupted and may be lost too. Each lost row is listed below so it can be restored by hand.");

            for (Runnable task : dropped) {
                if (task instanceof SaveTask save)
                    logger.severe(failText(save.data));
            }
        }

        closePool();

        if (wasInterrupted)
            Thread.currentThread().interrupt();
    }

    // Closes the connection pool
    private void closePool() {
        if (!(dataSource instanceof AutoCloseable closeable))
            return;

        try {
            closeable.close();
        } catch (Exception e) {
            logger.log(Level.SEVERE, "RandomServerSpawn could not close its database connection pool cleanly.", e);
        }
    }

    // The text logged when a save fails, with everything needed to put the row back by hand
    private String failText(PlayerData d) {
        return "RandomServerSpawn could not save a spawn to player.db. The player keeps it in memory until the server stops, but it is not in the database. To restore it, insert this row (columns uuid, world, x, y, z): uuid=" + d.id() + " world=" + worldKey + " x=" + d.x() + " y=" + d.y() + " z=" + d.z();
    }

    // Adds data to the db file
    public synchronized void addPlayerData(PlayerData data) {

        if (data.id() == null) {
            logger.warning("Skipped saving a spawn because the player has no profile id.");
            return;
        }

        final String currentWorld = worldKey;
        if (currentWorld == null) {
            logger.severe("RandomServerSpawn could not save a spawn because the world id is not set. " + failText(data));
            return;
        }

        final String sql = "INSERT OR REPLACE INTO players (uuid, world, x, y, z) VALUES (?, ?, ?, ?, ?);";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setString(1, data.id().toString());
            statement.setString(2, currentWorld);
            statement.setInt(3, data.x());
            statement.setInt(4, data.y());
            statement.setInt(5, data.z());

            statement.executeUpdate();
        } catch (SQLException e) {
            logger.log(Level.SEVERE, failText(data), e);
        }
    }

    // Gets the data from the db file
    public void getPlayerData() throws SQLException {
        final String currentWorld = worldKey;
        if (currentWorld == null)
            throw new IllegalStateException("RandomServerSpawn.worldKey was not set before the spawn database was loaded.");

        int total = 0;
        int loaded = 0;
        int otherWorld = 0;
        int corrupt = 0;

        final String sql = "SELECT uuid, world, x, y, z FROM players;";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql);
             final ResultSet resultSet = statement.executeQuery()) {

            while (resultSet.next()) {
                total++;

                final String uuidText = resultSet.getString("uuid");
                final String worldText = resultSet.getString("world");
                final Integer rowX = readInt(resultSet, "x");
                final Integer rowY = readInt(resultSet, "y");
                final Integer rowZ = readInt(resultSet, "z");

                try {
                    final UUID id = parseUuid(uuidText);

                    if (id == null || worldText == null || rowX == null || rowY == null || rowZ == null) {
                        corrupt++;
                        logger.severe(rowText(uuidText, worldText, rowX, rowY, rowZ));
                        continue;
                    }

                    if (!worldText.equals(currentWorld)) {
                        otherWorld++;
                        continue;
                    }

                    if (spawnMap.putIfAbsent(id, new PlayerData(id, rowX, rowY, rowZ)) == null)
                        loaded++;
                } catch (RuntimeException e) {
                    corrupt++;
                    logger.log(Level.SEVERE, rowText(uuidText, worldText, rowX, rowY, rowZ), e);
                }
            }
        } catch (SQLException e) {
            throw new SQLException("RandomServerSpawn could not read the players table of player.db (" + e.getMessage() + "). If player.db was made by an older version of this plugin it has no world column: stop the server, back up and delete plugins/RandomServerSpawn/player.db (this removes every saved spawn), then start again.", e);
        }

        if (corrupt > 0)
            logger.severe("RandomServerSpawn skipped " + corrupt + " unreadable row(s) in player.db (each one is listed above). A player whose row was skipped is treated as having no saved spawn, and gets a new random spawn at the next join.");

        if (total > 0 && otherWorld == total)
            logger.severe("RandomServerSpawn found " + total + " saved spawn(s) in player.db, but every one belongs to a different world than the current overworld (" + currentWorld + "), so none were loaded and every returning player will get a new random spawn. If you did not replace the world on purpose, its id may have changed: stop the server and check before players join.");
        else if (otherWorld > 0)
            logger.warning("RandomServerSpawn skipped " + otherWorld + " saved spawn(s) that belong to a different world than the current overworld (" + currentWorld + "). Those players get a new random spawn at their next join.");

        logger.info("RandomServerSpawn loaded " + loaded + " saved spawn(s) for world " + currentWorld + " (" + total + " row(s) in player.db).");
    }

    // Player data record
    public record PlayerData(UUID id, int x, int y, int z) {
    }

    // The unit of work queued on the writer thread. Saves one row, and logs a failure together with the row text
    private final class SaveTask implements Runnable {
        private final PlayerData data;

        private SaveTask(PlayerData data) {
            this.data = data;
        }

        @Override
        public void run() {
            try {
                addPlayerData(data);
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, failText(data), e);
            }
        }
    }
}
