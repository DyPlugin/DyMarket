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
                List.of(transaction("t1", "order-1")), Map.of(), null);
        store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 9000L))), List.of(), Map.of("t1", "t2"), null);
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
        store.save(List.of(), List.of(transaction("t1", "order-1")), Map.of(), null);
        store.save(List.of(), List.of(transaction("t2", "order-1")), Map.of(), null);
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
        List<SqliteStore.Notice> notices = store.notices(alice);
        assertEquals(1, notices.size());
        assertEquals(Map.of("{player}", "Bob", "{days}", "3"), notices.get(0).values());
        assertEquals(1, store.notices(alice).size(), "kept until the player saw it");
        store.deleteNotices(notices);
        assertTrue(store.notices(alice).isEmpty(), "notices are delivered once");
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
                new EconomyStore.AccountSnapshot(bob, "Bob", Map.of("money", 500L))), List.of(), Map.of(), null);
        assertEquals(10_000L, store.total("money"));
        assertEquals(3L, store.total("credits"));
    }

    @Test void aBatchWithAStoredTransactionStillSavesTheRest() throws Exception {
        open();
        store.save(List.of(), List.of(transaction("t1", null)), Map.of(), null);
        store.save(List.of(), List.of(transaction("t1", null), transaction("t2", null)), Map.of(), null);
        assertNotNull(store.transaction("t1"));
        assertNotNull(store.transaction("t2"));
        assertEquals(2, store.transactionCount(alice));
    }

    // ---- 1.0.0 ------------------------------------------------------------------------------------------

    @Test void aSaveAndItsWorkAreOneTransaction() throws Exception {
        open();
        assertThrows(IllegalStateException.class, () -> store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 5L))),
                List.of(transaction("t1", null)), Map.of(), () -> {
                    store.addNotice(alice, "x", Map.of());
                    store.transaction(() -> store.addNotice(alice, "y", Map.of()));
                    throw new IllegalStateException("stop");
                }));
        assertNull(store.loadAccount(alice));
        assertNull(store.transaction("t1"));
        assertTrue(store.notices(alice).isEmpty(), "a transaction inside joins the outer one");
        assertTrue(store.connection().getAutoCommit(), "ready for the next one");
    }

    @Test void aMergeThatFailsHalfwayMovesNothing() throws Exception {
        open();
        try (Statement statement = store.connection().createStatement()) {
            statement.executeUpdate("INSERT INTO auction_listings(id, seller, status) VALUES('1', '" + alice + "', 'ACTIVE')");
            statement.executeUpdate("INSERT INTO notes(id, owner, status) VALUES('n', '" + alice + "', 'WAITING')");
        }
        dev.dymarket.TestMoney.breakTable(store.connection(), "notes", "UPDATE");
        assertThrows(java.sql.SQLException.class, () -> store.mergeOwnership(alice, bob, "Bob"));
        assertEquals(1, dev.dymarket.TestMoney.onDisk(folder, "SELECT COUNT(*) FROM auction_listings WHERE seller = '" + alice + "'"));
        dev.dymarket.TestMoney.repair(store.connection(), "notes");
        store.mergeOwnership(alice, bob, "Bob");
        assertEquals(1, dev.dymarket.TestMoney.onDisk(folder, "SELECT COUNT(*) FROM auction_listings WHERE seller = '" + bob + "'"));
        assertEquals(1, dev.dymarket.TestMoney.onDisk(folder, "SELECT COUNT(*) FROM notes WHERE owner = '" + bob + "'"));
    }

    @Test void aBackupAfterACrashHasTheNewestChanges() throws Exception {
        open();
        store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 777L))), List.of(), Map.of(), null);
        File crashed = new File(folder, "crashed");
        assertTrue(crashed.mkdir());
        for (String name : List.of("data.db", "data.db-wal")) Files.copy(new File(folder, name).toPath(), new File(crashed, name).toPath());
        File backups = new File(crashed, "backups");
        SqliteStore.backup(new File(crashed, "data.db"), backups, LocalDate.of(2026, 12, 26), 7);
        SqliteStore copy = new SqliteStore(new File(backups, "data-2026-12-26.db"), Logger.getLogger("test"));
        copy.open();
        try {
            assertEquals(777L, copy.loadAccount(alice).balances().get("money"));
        } finally {
            copy.close();
        }
        assertEquals(1, backups.list((dir, name) -> name.endsWith(".db")).length, "no extra copy without an upgrade");
    }

    @Test void theEconomyReportSplitsMoneyByDirection() throws Exception {
        open();
        store.save(List.of(new EconomyStore.AccountSnapshot(alice, "Alice", Map.of("money", 9500L)),
                        new EconomyStore.AccountSnapshot(bob, "Bob", Map.of("money", 0L))),
                List.of(transaction("t1", null), new Transaction("t2", 1000L, TransactionKind.GIVE, "money", null, alice, 70, 0, 0, null, null, null),
                        new Transaction("t3", 1000L, TransactionKind.AH_TAX, "money", alice, null, 5, 0, 0, null, null, null),
                        new Transaction("t4", 10L, TransactionKind.GIVE, "money", null, alice, 1_000_000, 0, 0, null, null, null)), Map.of(), null);
        assertEquals(1, store.holders("money"));
        assertEquals(Set.of(new SqliteStore.KindTotal(TransactionKind.PAY, 1, 0, 0, 500), new SqliteStore.KindTotal(TransactionKind.GIVE, 1, 70, 0, 0),
                new SqliteStore.KindTotal(TransactionKind.AH_TAX, 1, 0, 5, 0)), Set.copyOf(store.totalsSince("money", 1000L)), "t4 is older");
        assertTrue(store.totalsSince("credits", 0).isEmpty());
    }
}
