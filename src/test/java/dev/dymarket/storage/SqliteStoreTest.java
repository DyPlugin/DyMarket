package dev.dymarket.storage;

import dev.dymarket.economy.EconomyStore;
import dev.dymarket.economy.Transaction;
import dev.dymarket.economy.TransactionKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class SqliteStoreTest {
    @TempDir File folder;
    SqliteStore store;
    final UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();

    SqliteStore open() throws Exception {
        store = new SqliteStore(new File(folder, "data.db"), Logger.getLogger("test"));
        store.open();
        return store;
    }

    @AfterEach void close() {
        if (store != null) store.close();
    }

    private Transaction transaction(String id, String external) {
        return new Transaction(id, 1000L, TransactionKind.PAY, "money", alice, bob, 500, 9500, 10500, "note", external, null);
    }

    @Test void createsEverySchemaTable() throws Exception {
        open();
        assertEquals(SqliteStore.SCHEMA, store.schemaVersion());
        Set<String> tables = new java.util.HashSet<>();
        try (Statement statement = store.connection().createStatement();
             ResultSet result = statement.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
            while (result.next()) tables.add(result.getString(1));
        }
        assertTrue(tables.containsAll(Set.of("accounts", "transactions", "auction_listings", "collect_box", "estate_listings",
                "estate_leases", "players", "meta")), tables.toString());
        store.close();
        open();
        assertEquals(SqliteStore.SCHEMA, store.schemaVersion(), "opening again keeps the schema");
    }

    @Test void aNewerSchemaIsRefused() throws Exception {
        open();
        store.setMeta("schema", "99");
        store.close();
        assertThrows(java.sql.SQLException.class, this::open);
        store = null;
    }

    @Test void balancesAndTransactionsRoundTrip() throws Exception {
        open();
        assertNull(store.loadAccount(alice));
        store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 9500L, "credits", 3L))),
                List.of(transaction("t1", "order-1")), Map.of());
        store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 9000L))), List.of(), Map.of("t1", "t2"));
        store.close();
        open();
        EconomyStore.StoredAccount loaded = store.loadAccount(alice);
        assertEquals("Alice", loaded.name());
        assertEquals(Map.of("money", 9000L, "credits", 3L), loaded.balances());
        assertEquals(transaction("t1", "order-1").withReversedBy("t2"), store.transaction("t1"));
        assertTrue(store.externalIdExists("order-1"));
        assertFalse(store.externalIdExists("order-2"));
        assertEquals(1, store.transactions(bob, 0, 10).size());
        assertEquals(1, store.transactionCount(alice));
        assertEquals(List.of(new SqliteStore.TopEntry(alice, "Alice", 9000L)), store.top("money", 10, Set.of()));
        assertTrue(store.top("money", 10, Set.of(alice)).isEmpty());
    }

    @Test void externalIdsAreUnique() throws Exception {
        open();
        store.save(List.of(), List.of(transaction("t1", "order-1")), Map.of());
        store.save(List.of(), List.of(transaction("t2", "order-1")), Map.of());
        assertNull(store.transaction("t2"), "the duplicate external id was not stored");
        assertThrows(java.sql.SQLException.class, () -> {
            try (Statement statement = store.connection().createStatement()) {
                statement.executeUpdate("INSERT INTO transactions(id, external_id) VALUES('t3', 'order-1')");
            }
        });
    }

    @Test void playersLanguagesNoticesAndMerge() throws Exception {
        open();
        store.upsertPlayer(alice, "Alice", 5L);
        store.setLanguage(alice, "tr");
        assertEquals("tr", store.player(alice).language());
        assertEquals(alice, store.playerByName("ALICE").id());
        store.setLanguage(alice, "auto");
        assertNull(store.player(alice).language());
        store.addNotice(alice, "estate.rent-ended", Map.of("{player}", "Bob", "{days}", "3"));
        List<SqliteStore.Notice> notices = store.takeNotices(alice);
        assertEquals(1, notices.size());
        assertEquals(Map.of("{player}", "Bob", "{days}", "3"), notices.get(0).values());
        assertTrue(store.takeNotices(alice).isEmpty(), "notices are delivered once");
        try (Statement statement = store.connection().createStatement()) {
            statement.executeUpdate("INSERT INTO auction_listings(id, seller, seller_name, status) VALUES('a1', '" + alice + "', 'Alice', 'ACTIVE')");
        }
        store.mergeOwnership(alice, bob, "Bob");
        try (Statement statement = store.connection().createStatement();
             ResultSet result = statement.executeQuery("SELECT seller, seller_name FROM auction_listings WHERE id = 'a1'")) {
            assertTrue(result.next());
            assertEquals(bob.toString(), result.getString(1));
            assertEquals("Bob", result.getString(2));
        }
        assertTrue(store.player(alice).name().contains("merged into Bob"));
    }

    @Test void numberedIdsContinueAfterTheHighestAndIgnoreOldRandomIds() throws Exception {
        open();
        try (java.sql.Statement statement = store.connection().createStatement()) {
            // Old random ids: six characters without 0 or 1 (listings), twelve hex characters (transactions).
            for (String id : List.of("ab2c3d", "987654", "7", "12", "10000"))
                statement.execute("INSERT INTO auction_listings(id, seller, status) VALUES('" + id + "', 's', 'SOLD')");
            for (String id : List.of("123456789012", "a1b2c3d4e5f6", "41", "9"))
                statement.execute("INSERT INTO transactions(id, ts, kind, currency, amount) VALUES('" + id + "', 0, 'GIVE', 'money', 1)");
        }
        assertEquals(10000, SqliteStore.maxNumericId(store.connection(), "auction_listings", "length(id) <> 6 OR id GLOB '*[01]*'"));
        assertEquals(41, store.maxTransactionId());
    }

    @Test void backupsKeepTheNewestSeven() throws Exception {
        File database = new File(folder, "data.db");
        Files.writeString(database.toPath(), "x");
        File backups = new File(folder, "backups");
        for (int day = 1; day <= 9; day++) SqliteStore.backup(database, backups, LocalDate.of(2026, 1, day), 7);
        assertEquals(7, backups.list().length);
        assertFalse(new File(backups, "data-2026-01-01.db").exists());
        assertTrue(new File(backups, "data-2026-01-09.db").exists());
    }

    // ---- 1.2.0 ------------------------------------------------------------------------------------------

    @Test void migratesASchemaOneDatabaseAndKeepsItsRows() throws Exception {
        File file = new File(folder, "data.db");
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)");
            statement.execute("INSERT INTO meta VALUES('schema', '1')");
            statement.execute("CREATE TABLE players(uuid TEXT PRIMARY KEY, name TEXT, language TEXT, last_seen INTEGER)");
            statement.execute("INSERT INTO players VALUES('" + alice + "', 'Alice', 'tr', 1234)");
            statement.execute("CREATE TABLE auction_listings(id TEXT PRIMARY KEY, seller TEXT, seller_name TEXT, item BLOB,"
                    + " amount INTEGER, price INTEGER, currency TEXT, created INTEGER, expires INTEGER, status TEXT, buyer TEXT, tax INTEGER DEFAULT 0)");
            statement.execute("INSERT INTO auction_listings(id, seller, status, price) VALUES('7', '" + bob + "', 'SOLD', 500)");
        }
        open();
        assertEquals(2, store.schemaVersion());
        SqliteStore.PlayerRow row = store.player(alice);
        assertEquals("Alice", row.name());
        assertEquals("tr", row.language());
        assertFalse(row.payBlocked(), "old rows take payments");
        try (Statement statement = store.connection().createStatement();
             ResultSet result = statement.executeQuery("SELECT price, sold, material FROM auction_listings WHERE id = '7'")) {
            assertTrue(result.next());
            assertEquals(500, result.getLong(1));
            assertEquals(0, result.getLong(2));
            assertNull(result.getString(3));
        }
        store.close();
        open();
        assertEquals(2, store.schemaVersion(), "a second start does not add the columns again");
    }

    @Test void payBlockedRoundTrip() throws Exception {
        open();
        store.upsertPlayer(alice, "Alice", 1000L);
        assertFalse(store.player(alice).payBlocked());
        store.setPayBlocked(alice, true);
        assertTrue(store.player(alice).payBlocked());
        assertEquals("Alice", store.player(alice).name(), "the name stays");
        store.setPayBlocked(alice, false);
        assertFalse(store.player(alice).payBlocked());
        store.setPayBlocked(bob, true);
        assertTrue(store.player(bob).payBlocked(), "works before the player was ever stored");
    }

    @Test void totalAddsPositiveBalancesOfOneCurrency() throws Exception {
        open();
        assertEquals(0, store.total("money"));
        store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 9500L, "credits", 3L)),
                new EconomyStore.AccountSnapshot(bob, "Bob", Map.of("money", 500L))), List.of(), Map.of());
        assertEquals(10_000L, store.total("money"));
        assertEquals(3L, store.total("credits"));
    }

    @Test void aBatchWithAStoredTransactionStillSavesTheRest() throws Exception {
        open();
        store.save(List.of(), List.of(transaction("t1", null)), Map.of());
        store.save(List.of(), List.of(transaction("t1", null), transaction("t2", null)), Map.of());
        assertNotNull(store.transaction("t1"));
        assertNotNull(store.transaction("t2"));
        assertEquals(2, store.transactionCount(alice));
    }
}
