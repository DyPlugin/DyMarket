package dev.dymarket;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Looks at data.db the way the next start would after a crash at this moment, and makes single tables refuse writes. */
public final class TestMoney {
    private TestMoney() {
    }

    /** One number from a copy of the database as it is on disk now. */
    public static long onDisk(File folder, String sql) throws Exception {
        Path copy = Files.createTempDirectory(folder.toPath(), "crash");
        for (String suffix : new String[] {"", "-wal"}) {
            Path from = folder.toPath().resolve("data.db" + suffix);
            if (Files.exists(from)) Files.copy(from, copy.resolve("data.db" + suffix), StandardCopyOption.REPLACE_EXISTING);
        }
        try (Connection open = DriverManager.getConnection("jdbc:sqlite:" + copy.resolve("data.db")); Statement statement = open.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getLong(1) : -1;
        }
    }

    /** Every account's balance of a currency on disk. */
    public static long accounts(File folder, String currency) throws Exception {
        return onDisk(folder, "SELECT COALESCE(SUM(balance), 0) FROM accounts WHERE currency = '" + currency + "'");
    }

    /** From now on {@code change} (INSERT, UPDATE or DELETE) on a table fails like a disk error. */
    public static void breakTable(Connection connection, String table, String change) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER broken_" + table + " BEFORE " + change + " ON " + table + " BEGIN SELECT RAISE(ABORT, 'disk full'); END");
        }
    }

    public static void repair(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TRIGGER broken_" + table);
        }
    }
}
