package com.github.thymaker.randomServerSpawn;

import org.bukkit.Bukkit;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.sql.*;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

// TODO: Rename variables and add comments
public class RSS_DatabaseManager {

    public DataSource dataSource;
    public Logger logger;

    public RSS_DatabaseManager(DataSource dataSource, Logger logger) {
        this.dataSource = dataSource;
        this.logger = logger;
    }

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

    // TODO: Add comments and better variable names
    public synchronized void addPlayerData() {

        boolean exists = playerDataList.stream()
                .anyMatch(data -> Objects.equals(data.playerDataID, playerID));

        if (exists) {
            return; // Already exists, do nothing
        }
        final String sql = "INSERT INTO players (uuid, x, y, z) VALUES (?, ?, ?, ?);";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setObject(1, playerID, Types.BINARY);
            statement.setInt(2, (int) x);
            statement.setInt(3, (int) y);
            statement.setInt(4, (int) z);

            statement.executeUpdate();

            // Update the local list safely *after* a successful database insert
            playerDataList.add(new PlayerData(playerID, x, y, z));

        } catch (SQLException e) {
            logger.severe(e.getMessage());
        }
    }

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

                double currPlayerX = resultSet.getInt("x");
                double currPlayerY = resultSet.getInt("y");
                double currPlayerZ = resultSet.getInt("z");

                playerDataList.add(new PlayerData(currPlayerID, currPlayerX, currPlayerY, currPlayerZ));
            }
        } catch (SQLException e) {
            logger.severe(e.getMessage());
        }
    }


    // TODO: Create a method that writes information to the database asynchronously
    static class PlayerData {
        UUID playerDataID;

        double playerDataX;
        double playerDataY;
        double playerDataZ;

        PlayerData(UUID playerDataID, double playerDataX, double playerDataY, double playerDataZ) {
            this.playerDataID = playerDataID;

            this.playerDataX = playerDataX;
            this.playerDataY = playerDataY;
            this.playerDataZ = playerDataZ;


        }


    }
}


