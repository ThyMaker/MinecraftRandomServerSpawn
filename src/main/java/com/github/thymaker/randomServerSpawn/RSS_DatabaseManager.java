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
    // S2: new. One shared text for the SQLException path and the RuntimeException path. It carries the player UUID and all three coordinates, so an admin can rebuild the lost row from the console log (uuid, x, y, z are the columns of the players table).
    private String failText(PlayerData d) {
        return "RandomServerSpawn could not save a spawn to player.db. The player keeps it in memory until the server stops, but it is not in the database. To restore it, insert this row: uuid=" + d.id() + " x=" + d.x() + " y=" + d.y() + " z=" + d.z();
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
            // S2: the old line logged only e.getMessage(), so the log never said whose spawn was lost and had no stack trace. It now logs the player UUID and the coordinates (failText) plus the exception itself, so an admin can recover the row from the log. The memory entry stays as it is.
            logger.log(Level.SEVERE, failText(data), e);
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
