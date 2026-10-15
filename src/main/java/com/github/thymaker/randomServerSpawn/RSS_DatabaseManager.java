package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;

import javax.sql.DataSource;
import java.sql.*;
import java.util.UUID;
import java.util.logging.Logger;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_DatabaseManager {

    // Variables used to read and write data to the db file
    public DataSource dataSource;
    public Logger logger;

    public RSS_DatabaseManager(DataSource dataSource, Logger logger) {
        this.dataSource = dataSource;
        this.logger = logger;
    }

    // Create the tables in the db file
    public void createPlayerTables() {
        final String sql = "CREATE TABLE IF NOT EXISTS players (uuid BINARY(16), x INT, y INT, z INT);";

        try (final Connection connection = this.getConnection()) {
            final PreparedStatement statement = connection.prepareStatement(sql);

            statement.execute();
        } catch (SQLException e) {
            logger.severe(e.getMessage());
        }
    }

    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    // Adds data to the db file
    public synchronized void addPlayerData() {

        // B2: copy the shared scratch id into a local once. It is still a static written by the join handler (removed in B3), so reading it once keeps the null check and every later use on the same value.
        final UUID idNow = playerID;

        // B2: a ConcurrentHashMap cannot hold a null key (containsKey and put throw NullPointerException), and a row with a NULL uuid could never be matched to a player anyway. A missing profile id is therefore logged and skipped instead of saved. The full null-id guard in the join handler arrives in B4.
        if (idNow == null) {
            logger.warning("Skipped saving a spawn because the player has no profile id.");
            return;
        }

        // B2: build the entry once and floor x, y and z here, the single point where the shared doubles become ints. The db row and the map entry below are both taken from this one object, so they can never differ after a restart (bug #12). Before, the db got (int) truncated values while memory kept the raw doubles.
        final PlayerData data = PlayerData.floored(idNow, x, y, z);

        // B2: ask the map directly instead of streaming over a list.
        if (spawnMap.containsKey(data.id())) {
            return; // Already exists, do nothing
        }
        final String sql = "INSERT INTO players (uuid, x, y, z) VALUES (?, ?, ?, ?);";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            // B2: the db now stores the floored ints of the same entry that goes into memory below.
            statement.setObject(1, data.id(), Types.BINARY);
            statement.setInt(2, data.x());
            statement.setInt(3, data.y());
            statement.setInt(4, data.z());

            statement.executeUpdate();

            // Update the local map safely *after* a successful database insert (same order as before; B4 moves the memory write first)
            spawnMap.put(data.id(), data);

        } catch (SQLException e) {
            logger.severe(e.getMessage());
        }
    }

    // Gets the data from the db file
    public void getPlayerData() {
        final String sql = "select * from players WHERE EXISTS (SELECT 1 FROM players);";

        try (final Connection connection = getConnection()) {
            final PreparedStatement statement = connection.prepareStatement(sql);
            final ResultSet resultSet = statement.executeQuery();

            while (resultSet.next()) {

                String uuidString = resultSet.getString("uuid");
                UUID currPlayerID = null;

                if (uuidString != null) {
                    // If it's a 36-char string or a 32-char hex string without hyphens
                    if (uuidString.length() == 36) {
                        currPlayerID = UUID.fromString(uuidString);
                    } else if (uuidString.length() == 32) {
                        // Handle unhyphenated hex strings just in case
                        String formatted = uuidString.replaceFirst(
                                "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}+)",
                                "$1-$2-$3-$4-$5"
                        );
                        currPlayerID = UUID.fromString(formatted);
                    }

                    Bukkit.getServer().getConsoleSender().sendMessage("TEST " + currPlayerID);
                }

                // B2: the columns are ints and the record holds ints, so they are read as ints (they were widened to doubles before).
                int currPlayerX = resultSet.getInt("x");
                int currPlayerY = resultSet.getInt("y");
                int currPlayerZ = resultSet.getInt("z");

                // B2: a ConcurrentHashMap rejects a null key, so a row whose uuid could not be read is skipped and logged. Without this, one such row would throw NullPointerException and abort the whole load, leaving every later row unloaded. The full per-row tolerance arrives in B7.
                if (currPlayerID == null) {
                    logger.warning("Skipped a players row with an unreadable uuid (x=" + currPlayerX + ", y=" + currPlayerY + ", z=" + currPlayerZ + ").");
                    continue;
                }

                // B2: putIfAbsent keeps the first row when a uuid appears twice, the same row the old list lookup (first match wins) would have found for a join.
                spawnMap.putIfAbsent(currPlayerID, new PlayerData(currPlayerID, currPlayerX, currPlayerY, currPlayerZ));
            }
        } catch (SQLException e) {
            logger.severe(e.getMessage());
        }
    }

    // Player data record
    // B2: replaces the old mutable class (package-private, double fields) with an immutable record of whole block ints. An immutable entry can be shared between threads with no copying or locking, and its equals compares the same ints that are stored in the db.
    public record PlayerData(UUID id, int x, int y, int z) {

        // B2: the only place a double position becomes a block position. Math.floor is used instead of an (int) cast, which truncates toward zero, so for negative coordinates the saved block is the one the position is really inside: -10.5 becomes -11, not -10.
        public static PlayerData floored(UUID id, double x, double y, double z) {
            return new PlayerData(id, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        }
    }
}
