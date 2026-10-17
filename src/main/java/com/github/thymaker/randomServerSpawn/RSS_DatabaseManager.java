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
    // B3: takes the finished PlayerData as an argument (bug #3). It used to read the shared statics playerID, x, y and z when this async task finally ran, about one tick after the join handler. A second new player joining in that window overwrote them, so both tasks saw the second player's id and the first player was never saved. The join handler now builds the entry once and each task carries its own, so the row and the map entry come from the object the caller already placed the player with.
    public synchronized void addPlayerData(PlayerData data) {

        // B3: a ConcurrentHashMap cannot hold a null key (containsKey and put throw NullPointerException), and a row with a NULL uuid could never be matched to a player anyway. A missing profile id is therefore logged and skipped instead of saved, exactly as in B2, now read from the argument instead of the static. The full null-id guard in the join handler arrives in B4.
        if (data.id() == null) {
            logger.warning("Skipped saving a spawn because the player has no profile id.");
            return;
        }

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
    // B3: PlayerData.floored(UUID, double, double, double) was deleted because it had no caller left. The search now returns whole block ints (RSS_SpawnFunctions.SpawnPos, floored once with Math.floor where the search ends), so nothing converts doubles to ints here any more. The floor-instead-of-truncate reason that was documented on it now lives on findOriginSpawn.
    public record PlayerData(UUID id, int x, int y, int z) {}
}
