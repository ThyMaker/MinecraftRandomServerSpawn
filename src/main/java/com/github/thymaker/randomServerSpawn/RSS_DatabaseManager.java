package com.github.thymaker.randomServerSpawn;

// S1: the org.bukkit.Bukkit import is removed. Its only use was the TEST console message in getPlayerData, which is deleted below (V6).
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
    // S1: now throws SQLException instead of catching it and logging only e.getMessage(). The caller (RandomServerSpawn.onEnable) treats any failure here as fatal and disables the plugin, so a failed table creation can no longer be missed. A RuntimeException from the Hikari pool or the driver passes through unchanged for the same reason.
    public void createPlayerTables() throws SQLException {
        final String sql = "CREATE TABLE IF NOT EXISTS players (uuid BINARY(16), x INT, y INT, z INT);";

        try (final Connection connection = this.getConnection()) {
            final PreparedStatement statement = connection.prepareStatement(sql);

            statement.execute();
        }
        // S1: the catch (SQLException e) that logged and swallowed the error is deleted on purpose. The try-with-resources still closes the connection when it throws.
    }

    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    // Adds data to the db file
    // B4: persist-only. The entry is already in spawnMap by the time this runs (RSS_SpawnFunctions.assignSpawn registers in memory first, then queues this), so the method no longer checks or writes memory. The old "already in the list" check would now skip every insert, because memory always has the entry first.
    // B3: takes the finished PlayerData as an argument (bug #3). It used to read the shared statics playerID, x, y and z when this async task finally ran, about one tick after the join handler. A second new player joining in that window overwrote them, so both tasks saw the second player's id and the first player was never saved. The join handler now builds the entry once and each task carries its own, so the row and the map entry come from the object the caller already placed the player with.
    public synchronized void addPlayerData(PlayerData data) {

        // B3: a row with a NULL uuid could never be matched to a player, so a missing profile id is logged and skipped instead of saved, read from the argument instead of the static.
        // B4: this method no longer touches the map, so the old ConcurrentHashMap null-key reason is gone, but the guard stays as a last line of defence for the db. The join handler now returns on a null id before anything is queued, so this should never trigger.
        if (data.id() == null) {
            logger.warning("Skipped saving a spawn because the player has no profile id.");
            return;
        }

        // B4: the "already exists" check that stood here (B2: spawnMap.containsKey) is deleted on purpose. Memory is written first now, so the check would return before every insert and no row would ever be saved. Duplicate rows are prevented earlier instead: assignSpawn registers each UUID once under its lock and queues exactly one insert for it.
        final String sql = "INSERT INTO players (uuid, x, y, z) VALUES (?, ?, ?, ?);";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            // B2: the db now stores the floored ints of the same entry that goes into memory below.
            statement.setObject(1, data.id(), Types.BINARY);
            statement.setInt(2, data.x());
            statement.setInt(3, data.y());
            statement.setInt(4, data.z());

            statement.executeUpdate();

            // B4: the spawnMap.put that followed a successful insert is deleted. assignSpawn writes memory before queueing this insert, so the entry is already there, and a second write here could race with a newer registration.

        } catch (SQLException e) {
            logger.severe(e.getMessage());
        }
    }

    // Gets the data from the db file
    // S1: now throws SQLException for the same reason as createPlayerTables: a load that fails must stop the plugin instead of leaving it running with an empty or partial spawnMap. A single unreadable uuid is still only skipped with a warning (the existing null check below). B7 (Task 12) adds the full per-row tolerance.
    public void getPlayerData() throws SQLException {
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

                    // S1: deleted the leftover console message "TEST <uuid>" that was printed for every row (V6). It was debug output, and it called the Bukkit API from the thread that ran the load.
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
        }
        // S1: the catch (SQLException e) that logged and swallowed the error is deleted on purpose. The try-with-resources still closes the connection when it throws, and onEnable clears any partially loaded rows.
    }

    // Player data record
    // B2: replaces the old mutable class (package-private, double fields) with an immutable record of whole block ints. An immutable entry can be shared between threads with no copying or locking, and its equals compares the same ints that are stored in the db.
    // B3: PlayerData.floored(UUID, double, double, double) was deleted because it had no caller left. The search now returns whole block ints (RSS_SpawnFunctions.SpawnPos, floored once with Math.floor where the search ends), so nothing converts doubles to ints here any more. The floor-instead-of-truncate reason that was documented on it now lives on findOriginSpawn.
    public record PlayerData(UUID id, int x, int y, int z) {}
}
