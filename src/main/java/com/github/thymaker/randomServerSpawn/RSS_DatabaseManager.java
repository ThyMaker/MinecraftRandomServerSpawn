package com.github.thymaker.randomServerSpawn;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public class RSS_DatabaseManager {

    public void connect() throws ClassNotFoundException, SQLException {
        Class.forName("org.sqlite.JDBC");
        Connection connection = DriverManager.getConnection("jdbc:sqlite:plugins/Random Server Spawn/players.db");
    }


}
