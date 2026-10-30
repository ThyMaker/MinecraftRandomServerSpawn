package com.github.thymaker.randomServerSpawn;

// S1: the org.bukkit.Bukkit import is removed. Its only use was the TEST console message in getPlayerData, which is deleted below (V6).
import javax.sql.DataSource;
import java.sql.*;
import java.util.List;
import java.util.UUID;
// S2: ExecutorService and Executors build the single writer thread, and Level lets a failed save be logged at SEVERE together with its stack trace.
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
// S3: RejectedExecutionException is what the writer throws once it is shut down, TimeUnit is the unit of the flush wait, and AtomicBoolean lets shutdown() run its work only once.
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import static com.github.thymaker.randomServerSpawn.RandomServerSpawn.*;

public class RSS_DatabaseManager {

    // Variables used to read and write data to the db file
    public DataSource dataSource;
    public Logger logger;

    // The one thread that performs every insert into the db file
    // S2: new (V2). Saves used to run as Bukkit async tasks, which run on a cached pool with no ordering between tasks and which Bukkit cancels at disable without letting them finish. One plugin-owned thread gives saves in the exact order they were queued, matches SQLite's one-writer-at-a-time locking, and is something S3 can flush and close at shutdown.
    // S2: the thread is named RSS-DB so it can be found in a thread dump or profiler.
    // S2: the thread is a daemon on purpose. Until S3 adds shutdown() nothing stops this executor, and a normal thread would keep the JVM alive after the server stops. A daemon cannot hold the server up. The cost until S3 is that a save still queued at the moment of a stop can be lost, which is the same as the old Bukkit tasks being cancelled at disable. S3 closes that gap.
    // S2: creating the executor starts no thread. The thread is created by the first queueInsert, so a plugin whose boot fails (S1) never starts one.
    // S3: shutdown() below now stops this executor when the plugin is disabled. It first lets every save that is already queued finish, so the S2 gap (a save still queued at the moment of a stop could be lost) is closed. The thread stays a daemon on purpose: shutdown() waits for it explicitly, and if a stuck save makes that wait time out, a daemon still cannot keep the JVM alive.
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
        final Thread writerThread = new Thread(task, "RSS-DB");
        writerThread.setDaemon(true);
        return writerThread;
    });

    // The longest shutdown() waits for the queued saves to finish before it gives up on them, in seconds
    // S3: new. The plan fixes this at 10. Blocking the main thread for up to this long happens only while the plugin is being disabled, and 10 seconds is far below the 60 second watchdog default, so it is accepted. A normal stop has nothing or a few saves queued and returns at once.
    private static final long flushWaitSec = 10;

    // Set to true by the first shutdown() call so that any later call does nothing
    // S3: new. onDisable can run more than once for one manager (for example after the failed-boot disablePlugin call of S1, and again if the server then stops), and closing a pool or draining a writer twice must not log errors or wait again.
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    public RSS_DatabaseManager(DataSource dataSource, Logger logger) {
        this.dataSource = dataSource;
        this.logger = logger;
    }

    // Create the tables in the db file
    // S1: now throws SQLException instead of catching it and logging only e.getMessage(). The caller (RandomServerSpawn.onEnable) treats any failure here as fatal and disables the plugin, so a failed table creation can no longer be missed. A RuntimeException from the Hikari pool or the driver passes through unchanged for the same reason.
    // B7: new table shape (bug #14, decision D2). uuid is the PRIMARY KEY and is stored as TEXT (the 36-character UUID string), so one UUID can never own two rows and any SQLite viewer can read it. The old BINARY(16) column depended on how the driver stored a UUID object, which was never confirmed on a real server.
    // B7: world holds the id of the overworld the spawn was made in (RandomServerSpawn.worldKey), so rows left over from a replaced world are never loaded into a different one. x, y and z are NOT NULL so a half-written row cannot exist. uuid has no NOT NULL on purpose (the plan's exact shape), and SQLite allows NULL in a non-integer PRIMARY KEY, so getPlayerData skips such a row instead of trusting the table.
    // B7: CREATE TABLE IF NOT EXISTS never alters a table that already exists, so a player.db made before B7 keeps its old columns. That is deliberate (D2: no migration code, the leftover file is deleted). getPlayerData then fails on the missing world column and S1 disables the plugin loudly instead of running on a table it cannot use.
    // B7: the statement is now in the same try-with-resources as the connection. It used to stay open until the connection closed.
    public void createPlayerTables() throws SQLException {
        final String sql = "CREATE TABLE IF NOT EXISTS players (uuid TEXT PRIMARY KEY, world TEXT NOT NULL, x INT NOT NULL, y INT NOT NULL, z INT NOT NULL);";

        try (final Connection connection = this.getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.execute();
        }
        // S1: the catch (SQLException e) that logged and swallowed the error is deleted on purpose. The try-with-resources still closes the connection when it throws.
    }

    public Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    // Queues one insert on the RSS-DB writer thread and returns at once. Safe to call from any thread, including while holding the registration lock.
    // S2: new (V2). It never blocks, because the executor's queue is unbounded and execute() only appends to it. That is what lets assignSpawn (and every later registration path: tryRegister in S4, the re-roll worker and respawn path in B12) call it INSIDE the same lock hold as the spawnMap write. Doing both under one hold keeps the queue in the same order as the map: two registrations for one UUID could otherwise reach the queue in the opposite order from the map, and the database would keep the older spawn.
    // S2: execute() is used instead of submit() on purpose. submit() stores a thrown exception in a Future nobody reads, so a failed save would vanish without a trace.
    // S2: addPlayerData already logs an SQLException. The catch below is for everything else, such as a RuntimeException from the Hikari pool or the driver, which would otherwise escape the writer thread with no line naming the player. It logs the same recoverable row text and keeps the writer alive for the next insert.
    // S2: the in-memory entry is never touched here, so a failed save leaves the player with their spawn in memory for this session, as before.
    public void queueInsert(PlayerData d) {
        // S2: a null entry cannot be saved or described. It is logged and ignored instead of failing later inside the writer thread.
        if (d == null) {
            logger.warning("Skipped queueing a spawn save because the entry is null.");
            return;
        }

        // S3: the lambda that stood here moved into the SaveTask class below, with the same body and the same RuntimeException catch from S2, so a save behaves exactly as before. It is a named class so shutdown() can read the rows of saves that never ran.
        try {
            writer.execute(new SaveTask(d));
        } catch (RejectedExecutionException e) {
            // S3: execute() throws this once shutdown() has been called (the server is stopping or the plugin was disabled). A join handler calls this method while it holds the registration lock, so the exception must never reach it. The spawn stays in memory, but memory is about to be lost, so the row text is logged at SEVERE for an admin to restore by hand. No stack trace is logged on purpose, because this is an expected condition at shutdown and not a bug.
            logger.severe("RandomServerSpawn tried to save a spawn after its database writer was shut down (the server is stopping or the plugin was disabled), so it was not saved. " + failText(d));
        }
    }

    // The unit of work queued on the writer thread: saves one row, and logs a failure together with the row text
    // S3: new. It replaces the lambda that queueInsert used to pass to writer.execute (same behaviour, see run). It must be a named class so that shutdownNow() in shutdown() can hand back the saves that never started and the shutdown log can read each one's row to print the text an admin needs to restore it. A lambda hides what it captured.
    // S3: it is a non-static inner class on purpose, because run() calls addPlayerData and uses the manager's logger and failText.
    private final class SaveTask implements Runnable {
        private final PlayerData data;

        private SaveTask(PlayerData data) {
            this.data = data;
        }

        @Override
        public void run() {
            // S3: addPlayerData already logs an SQLException itself (S2). This catch is for everything else, such as a RuntimeException from the Hikari pool or the driver, so it is logged with the row text and the writer thread survives for the next save.
            try {
                addPlayerData(data);
            } catch (RuntimeException e) {
                logger.log(Level.SEVERE, failText(data), e);
            }
        }
    }

    // Stops the writer after it has saved everything already queued, then closes the connection pool. Called from onDisable on the main thread.
    // S3: new (V5, and the "pool never closed" item of bug #14). Before this, onDisable was empty, so a save still queued at a stop could be lost and the Hikari pool was never closed.
    // S3: it must stay a plain (not synchronized) method. addPlayerData is synchronized on this manager and runs on the writer thread, so a synchronized shutdown() that waits for the writer would deadlock until the timeout.
    // S3: it also never needs the main thread: the writer touches only JDBC and the logger, never the Bukkit API, so the main thread can block here safely.
    public void shutdown() {
        // S3: run once only. A second call returns at once, so the pool is not closed twice and nothing waits or logs again.
        if (!stopped.compareAndSet(false, true))
            return;

        // S3: an interrupt that arrives during the wait is remembered here and re-applied on the last line. Catching it clears the thread's flag, which is what lets shutdownNow() and the pool close below run to the end instead of being cut short.
        boolean wasInterrupted = false;
        boolean finished = false;

        // S3: shutdown() lets every save that is already queued run to the end and makes execute() reject new ones. awaitTermination then blocks until the writer has drained, or until the time is up.
        writer.shutdown();
        try {
            finished = writer.awaitTermination(flushWaitSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            wasInterrupted = true;
        }

        if (!finished) {
            // S3: the flush did not finish in time (a stuck database) or the wait was interrupted. shutdownNow() returns the saves that never started and interrupts the one that is running. The summary line carries the count of the saves that never started. A save that was running is not in that list, so the text says it may be lost too (its own failure line, with the row, is written by the writer thread if the driver reacts to the interrupt).
            final List<Runnable> dropped = writer.shutdownNow();
            logger.severe("RandomServerSpawn could not finish saving spawns before shutdown (limit " + flushWaitSec + " seconds, or the shutdown was interrupted). " + dropped.size() + " queued save(s) never started and are lost, and a save that was running was interrupted and may be lost too. Each lost row is listed below so it can be restored by hand.");

            // S3: one line per lost row in the same recoverable format S2 uses for a failed save (uuid and all three coordinates), so an admin can rebuild every lost row from the console log. The pool is closed right after this, without waiting for the interrupted save, which follows the plan.
            for (Runnable task : dropped) {
                if (task instanceof SaveTask save)
                    logger.severe(failText(save.data));
            }
        }

        closePool();

        // S3: hand the interrupt back to the caller so the thread still knows it was interrupted.
        if (wasInterrupted)
            Thread.currentThread().interrupt();
    }

    // Closes the connection pool, and never throws
    // S3: new. The manager only knows its data source as a javax.sql.DataSource, which has no close(). The real one is a HikariDataSource, which is AutoCloseable, so it is closed through that interface. Any other kind of data source is left alone. Pool failures are logged with the stack trace and swallowed, because this runs during disable and must not throw out of onDisable.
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
    // B7: the text now also carries the world id (world=...), because the row has a world column. A row restored by hand without it would be skipped at the next load, since the loader only reads rows of the current world. worldKey is a cached volatile static, so building this text never calls the world, which matters because queueInsert can call it from a login thread.
    // S2: new. One shared text for the SQLException path and the RuntimeException path. It carries the player UUID and all three coordinates, so an admin can rebuild the lost row from the console log (uuid, x, y, z are the columns of the players table).
    private String failText(PlayerData d) {
        return "RandomServerSpawn could not save a spawn to player.db. The player keeps it in memory until the server stops, but it is not in the database. To restore it, insert this row (columns uuid, world, x, y, z): uuid=" + d.id() + " world=" + worldKey + " x=" + d.x() + " y=" + d.y() + " z=" + d.z();
    }

    // Adds data to the db file
    // S2: runs on the RSS-DB writer thread (queueInsert), never on the main or the login thread. It stays public and synchronized, so a direct call still works. With one writer the lock is never contended.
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
        // B7: INSERT OR REPLACE (bug #14). Memory is the source of truth, because a write only reaches this method after the registration lock accepted it (S2), so replacing is safe. It overwrites a stale row of the same UUID: a row from another world (those are skipped at load, so the player gets a fresh spawn under D3), a row a re-roll replaces (Task 16), or a duplicate save. With the PRIMARY KEY a plain INSERT would throw on all of those.
        // B7: the world id comes from the cached worldKey, never from the world, so this runs on the writer thread with no world call. A null worldKey cannot happen after onEnable (it is set before the database boot), but a NOT NULL column would turn it into a confusing SQL error, so it is caught here and logged with the row text instead.
        final String currentWorld = worldKey;
        if (currentWorld == null) {
            logger.severe("RandomServerSpawn could not save a spawn because the world id is not set. " + failText(data));
            return;
        }

        final String sql = "INSERT OR REPLACE INTO players (uuid, world, x, y, z) VALUES (?, ?, ?, ?, ?);";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql)) {

            // B2: the db now stores the floored ints of the same entry that goes into memory below.
            // B7: the uuid is written as its 36-character text with an explicit toString (bug #14). setObject with Types.BINARY left the stored form to the driver. Column 2 is the world id, and x, y and z moved to columns 3 to 5.
            statement.setString(1, data.id().toString());
            statement.setString(2, currentWorld);
            statement.setInt(3, data.x());
            statement.setInt(4, data.y());
            statement.setInt(5, data.z());

            statement.executeUpdate();

            // B4: the spawnMap.put that followed a successful insert is deleted. assignSpawn writes memory before queueing this insert, so the entry is already there, and a second write here could race with a newer registration.

        } catch (SQLException e) {
            // S2: the old line logged only e.getMessage(), so the log never said whose spawn was lost and had no stack trace. It now logs the player UUID and the coordinates (failText) plus the exception itself, so an admin can recover the row from the log. The memory entry stays as it is.
            logger.log(Level.SEVERE, failText(data), e);
        }
    }

    // Gets the data from the db file
    // S1: now throws SQLException for the same reason as createPlayerTables: a load that fails must stop the plugin instead of leaving it running with an empty or partial spawnMap.
    // B7: rewritten (bug #14, the corrupt-row case of bug #2, decision D3). Four changes. (1) Only rows whose world column equals worldKey are loaded, so the spawns of a replaced world never leak into a new one. Those players simply have no row and get a fresh random spawn at their next join (D3), which replaces the stale row. (2) Each row is checked on its own: a malformed or NULL uuid, a NULL world or a NULL coordinate skips that row with one SEVERE line holding its contents, and the load goes on. The old code let a bad 36-character uuid throw out of the loop, which disabled the plugin over one bad row. (3) Connection, statement and result set are all closed by try-with-resources (the statement and result set used to stay open). (4) Only a real SQL failure (an unreadable file, a missing table or column) aborts the load, and S1 then disables the plugin.
    // B7: this runs synchronously on the main thread inside onEnable (S1) and must never touch the world, which is why the world id comes from the cached worldKey.
    public void getPlayerData() throws SQLException {
        // B7: the world id this load is for. onEnable sets it before the database boot, so null is a coding error. It fails the boot (S1 disables the plugin) instead of loading nothing and treating every returning player as new.
        final String currentWorld = worldKey;
        if (currentWorld == null)
            throw new IllegalStateException("RandomServerSpawn.worldKey was not set before the spawn database was loaded.");

        // B7: counters for the summary lines after the loop. total = every row read, loaded = rows put into spawnMap, otherWorld = rows of another world, corrupt = unreadable rows.
        int total = 0;
        int loaded = 0;
        int otherWorld = 0;
        int corrupt = 0;

        // B7: every column is named, in one fixed order, and the world filter is applied below in Java instead of in SQL. That lets the loader count the rows it skips, which a WHERE clause would hide. A table with no world column (made before B7) fails right here, when the statement is prepared.
        final String sql = "SELECT uuid, world, x, y, z FROM players;";

        try (final Connection connection = getConnection();
             final PreparedStatement statement = connection.prepareStatement(sql);
             final ResultSet resultSet = statement.executeQuery()) {

            while (resultSet.next()) {
                total++;

                // B7: the raw values are read first, outside the per-row try, so a column read that really fails (a SQL error) still aborts the load, while a bad VALUE only skips its row. The coordinates are Integer so a SQL NULL stays different from 0.
                final String uuidText = resultSet.getString("uuid");
                final String worldText = resultSet.getString("world");
                final Integer rowX = readInt(resultSet, "x");
                final Integer rowY = readInt(resultSet, "y");
                final Integer rowZ = readInt(resultSet, "z");

                // B7: the per-row try. Anything unexpected while turning one row into an entry (a RuntimeException from a driver quirk) skips that row and is logged with its stack trace, and never reaches the rest of the load.
                try {
                    final UUID id = parseUuid(uuidText);

                    // B7: a row with an unreadable uuid, a missing world or a missing coordinate cannot be used. A ConcurrentHashMap also rejects a null key, so such a row must never reach spawnMap.
                    if (id == null || worldText == null || rowX == null || rowY == null || rowZ == null) {
                        corrupt++;
                        logger.severe(rowText(uuidText, worldText, rowX, rowY, rowZ));
                        continue;
                    }

                    // B7: a row from another world is counted, not logged one by one (a replaced world could hold thousands). It is reported once after the loop.
                    if (!worldText.equals(currentWorld)) {
                        otherWorld++;
                        continue;
                    }

                    // B2: putIfAbsent keeps the first row when a uuid appears twice. With the B7 PRIMARY KEY that cannot happen in a table this plugin made, but a hand-edited file could still try it.
                    if (spawnMap.putIfAbsent(id, new PlayerData(id, rowX, rowY, rowZ)) == null)
                        loaded++;
                } catch (RuntimeException e) {
                    corrupt++;
                    logger.log(Level.SEVERE, rowText(uuidText, worldText, rowX, rowY, rowZ), e);
                }
            }
        } catch (SQLException e) {
            // B7: the most likely cause on a real server is a player.db left over from before B7, which has no world column (decision D2 deletes it, and this is the safety net when that is forgotten). The message says so and keeps the original exception as the cause, so S1's SEVERE line still shows the driver error and its stack trace. The text is conditional because other SQL errors (an unreadable file, a locked database) land here too.
            throw new SQLException("RandomServerSpawn could not read the players table of player.db (" + e.getMessage() + "). If player.db was made by an older version of this plugin it has no world column: stop the server, back up and delete plugins/RandomServerSpawn/player.db (this removes every saved spawn), then start again.", e);
        }

        // B7: the summary lines. Unreadable rows: one final count after the per-row lines above.
        if (corrupt > 0)
            logger.severe("RandomServerSpawn skipped " + corrupt + " unreadable row(s) in player.db (each one is listed above). A player whose row was skipped is treated as having no saved spawn, and gets a new random spawn at the next join.");

        // B7: rows of another world. If EVERY row belongs to another world the world id has probably changed (a copied or regenerated world folder), and the admin should look before players are re-spawned, so that case is one SEVERE line. A partial mismatch is one WARNING.
        if (total > 0 && otherWorld == total)
            logger.severe("RandomServerSpawn found " + total + " saved spawn(s) in player.db, but every one belongs to a different world than the current overworld (" + currentWorld + "), so none were loaded and every returning player will get a new random spawn. If you did not replace the world on purpose, its id may have changed: stop the server and check before players join.");
        else if (otherWorld > 0)
            logger.warning("RandomServerSpawn skipped " + otherWorld + " saved spawn(s) that belong to a different world than the current overworld (" + currentWorld + "). Those players get a new random spawn at their next join.");

        // B7: one INFO line with the counts and the world id, so an admin can compare the loaded count with the table and see that the world id is the same across restarts.
        logger.info("RandomServerSpawn loaded " + loaded + " saved spawn(s) for world " + currentWorld + " (" + total + " row(s) in player.db).");
    }

    // Reads an int column and returns null when the SQL value is NULL
    // B7: new. ResultSet.getInt returns 0 for NULL, which would turn a missing coordinate into a real spawn at 0. wasNull must be asked right after the read, so both calls live in this one helper.
    private static Integer readInt(ResultSet resultSet, String column) throws SQLException {
        final int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : Integer.valueOf(value);
    }

    // Turns the stored text into a UUID, or null when it is not a well-formed UUID
    // B7: new (the corrupt-row case of bug #2). UUID.fromString is lenient: it accepts shapes such as 1-1-1-1-1 and turns them into a different, valid UUID. Requiring the parsed value to print back as the same text rejects those, so only a real 36-character UUID (any letter case) is accepted. The old 32-character no-hyphen branch is gone, because B7 always writes the hyphenated text.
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
    // B7: new. Shows every raw column, so an admin can fix the row or delete it by hand. A NULL column prints as the word null.
    private static String rowText(String uuidText, String worldText, Integer rowX, Integer rowY, Integer rowZ) {
        return "RandomServerSpawn skipped an unreadable row in player.db: uuid=" + uuidText + " world=" + worldText + " x=" + rowX + " y=" + rowY + " z=" + rowZ;
    }

    // Player data record
    // B2: replaces the old mutable class (package-private, double fields) with an immutable record of whole block ints. An immutable entry can be shared between threads with no copying or locking, and its equals compares the same ints that are stored in the db.
    // B3: PlayerData.floored(UUID, double, double, double) was deleted because it had no caller left. The search now returns whole block ints (RSS_SpawnFunctions.SpawnPos, floored once with Math.floor where the search ends), so nothing converts doubles to ints here any more. The floor-instead-of-truncate reason that was documented on it now lives on findOriginSpawn.
    public record PlayerData(UUID id, int x, int y, int z) {}
}
