package com.github.thymaker.randomServerSpawn;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public class RSS_DatabaseManager {

    // Creates a connection to the database
    public void connect() throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        Connection connection = DriverManager.getConnection("jdbc:sqlite:plugins/Random Server Spawn/players.db");
    }

    // TODO: Create a method that writes information to the database asynchronously

}
