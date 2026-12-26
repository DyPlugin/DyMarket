package dev.dymarket.auction;

import dev.dymarket.storage.SqliteStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** The SQLite side of the auction house against a real database file in a temporary folder. */
class AuctionStoreTest {
    @TempDir File folder;
    SqliteStore sqlite;
    AuctionStore store;
    final UUID seller = UUID.randomUUID(), buyer = UUID.randomUUID();

    @BeforeEach void open() throws Exception {
        sqlite = new SqliteStore(new File(folder, "data.db"), Logger.getLogger("test"));
        sqlite.open();
        store = new AuctionStore(sqlite, Logger.getLogger("test"));
        store.prepare();
    }

    @AfterEach void close() {
        sqlite.close();
    }

    private Listing listing(String id, long created) {
        return new Listing(id, seller, "Seller", new byte[]{2, 7, 9}, 16, 12_345, "money", created, created + 1000, 500,
                ListingStatus.ACTIVE, null);
    }

    @Test void listingsRoundTrip() throws Exception {
        store.insert(listing("bbb", 20));
        store.insert(listing("aaa", 10));
        List<Listing> active = store.loadActive();
        assertEquals(List.of("aaa", "bbb"), active.stream().map(Listing::id).toList(), "oldest first");
        Listing read = active.get(0);
        assertEquals(seller, read.seller());
        assertEquals("Seller", read.sellerName());
        assertArrayEquals(new byte[]{2, 7, 9}, read.item());
        assertEquals(16, read.amount());
        assertEquals(12_345, read.price());
        assertEquals("money", read.currency());
        assertEquals(1010, read.expires());
        assertEquals(500, read.taxBasisPoints());
        assertEquals(ListingStatus.ACTIVE, read.status());
        assertNull(read.buyer());
        assertThrows(java.sql.SQLException.class, () -> store.insert(listing("aaa", 30)), "ids are unique");
    }

    @Test void transitionsOnlyApplyFromTheExpectedStatus() throws Exception {
        store.insert(listing("aaa", 10));
        assertTrue(store.transition("aaa", ListingStatus.ACTIVE, ListingStatus.SOLD, buyer));
        assertFalse(store.transition("aaa", ListingStatus.ACTIVE, ListingStatus.SOLD, UUID.randomUUID()), "sold only once");
        Listing sold = store.find("aaa");
        assertEquals(ListingStatus.SOLD, sold.status());
        assertEquals(buyer, sold.buyer());
        assertTrue(store.loadActive().isEmpty());
        assertTrue(store.transition("aaa", ListingStatus.SOLD, ListingStatus.ACTIVE, null), "a refunded sale goes back on sale");
        assertEquals(1, store.loadActive().size());
        assertFalse(store.transition("zzz", ListingStatus.ACTIVE, ListingStatus.SOLD, buyer));
    }

    @Test void retiringMovesTheItemToTheCollectionBoxInOneStep() throws Exception {
        store.insert(listing("aaa", 10));
        assertTrue(store.transitionToCollect("aaa", ListingStatus.EXPIRED, seller, CollectEntry.EXPIRED, 777) > 0);
        assertEquals(-1, store.transitionToCollect("aaa", ListingStatus.EXPIRED, seller, CollectEntry.EXPIRED, 778), "only once");
        assertEquals(ListingStatus.EXPIRED, store.find("aaa").status());
        List<CollectEntry> box = store.collectBox(seller);
        assertEquals(1, box.size());
        assertArrayEquals(new byte[]{2, 7, 9}, box.get(0).item());
        assertEquals(CollectEntry.EXPIRED, box.get(0).reason());
        assertEquals(777, box.get(0).timestamp());
        assertEquals(12_345, box.get(0).price(), "the last price, for /ah relist");
        assertEquals("money", box.get(0).currency());
        assertTrue(box.get(0).relistable());
    }

    @Test void collectionBoxEntriesBelongToTheirOwner() throws Exception {
        long first = store.addCollect(buyer, new byte[]{1}, CollectEntry.PURCHASE, 1);
        store.addCollect(buyer, new byte[]{2}, CollectEntry.PURCHASE, 2);
        store.addCollect(seller, new byte[]{3}, CollectEntry.CANCELLED, 3);
        assertEquals(2, store.collectCount(buyer));
        assertNull(store.collectEntry(first, seller), "only the owner takes an entry");
        assertArrayEquals(new byte[]{1}, store.collectEntry(first, buyer).item());
        store.collectReason(first, CollectEntry.FULL_INVENTORY);
        assertEquals(CollectEntry.FULL_INVENTORY, store.collectEntry(first, buyer).reason());
        assertTrue(store.deleteCollect(first));
        assertFalse(store.deleteCollect(first), "taken once");
        assertEquals(1, store.collectCount(buyer));
        assertEquals(1, store.collectCount(seller), "other boxes untouched");
        assertFalse(store.collectBox(seller).get(0).relistable(), "an entry from an older version has no price");
    }

    @Test void aSaleAndItsPaymentAreOneDatabaseTransaction() throws Exception {
        store.insert(listing("aaa", 10));
        var account = new dev.dymarket.economy.EconomyStore.AccountSnapshot(buyer, "Buyer", java.util.Map.of("money", 5L));
        assertThrows(IllegalStateException.class, () -> sqlite.save(List.of(account), List.of(), java.util.Map.of(), () -> {
            assertTrue(store.sell("aaa", buyer, "DIAMOND", 5) > 0);
            throw new IllegalStateException("crash");
        }));
        assertEquals(ListingStatus.ACTIVE, store.find("aaa").status(), "the sale is undone with the payment");
        assertEquals(0, store.collectCount(buyer));
        assertNull(sqlite.loadAccount(buyer));
        sqlite.save(List.of(account), List.of(), java.util.Map.of(), () -> store.sell("aaa", buyer, "DIAMOND", 5));
        assertEquals(ListingStatus.SOLD, store.find("aaa").status());
        assertEquals(1, store.collectCount(buyer));
        assertEquals(5L, sqlite.loadAccount(buyer).balances().get("money"));
    }

    @Test void oneDamagedRowDoesNotHideTheOthers() throws Exception {
        store.insert(listing("aaa", 10));
        store.insert(listing("bbb", 20));
        try (Statement statement = sqlite.connection().createStatement()) {
            statement.executeUpdate("UPDATE auction_listings SET seller = 'nobody' WHERE id = 'aaa'");
        }
        assertEquals(List.of("bbb"), store.loadActive().stream().map(Listing::id).toList());
        try (Statement statement = sqlite.connection().createStatement(); var rows = statement.executeQuery("SELECT COUNT(*) FROM auction_listings")) {
            assertTrue(rows.next());
            assertEquals(2, rows.getInt(1), "the damaged row stays in the file");
        }
    }

    @Test void mergeMovesListingsAndTheCollectionBox() throws Exception {
        store.insert(listing("aaa", 10));
        store.addCollect(seller, new byte[]{1}, CollectEntry.EXPIRED, 1);
        sqlite.mergeOwnership(seller, buyer, "Buyer");
        Listing moved = store.loadActive().get(0);
        assertEquals(buyer, moved.seller());
        assertEquals("Buyer", moved.sellerName());
        assertEquals(1, store.collectCount(buyer));
        assertEquals(0, store.collectCount(seller));
    }

    @Test void prepareAddsTheTaxColumnToOlderTables() throws Exception {
        try (Statement statement = sqlite.connection().createStatement()) {
            statement.execute("DROP TABLE auction_listings");
            statement.execute("CREATE TABLE auction_listings(id TEXT PRIMARY KEY, seller TEXT, seller_name TEXT, item BLOB,"
                    + " amount INTEGER, price INTEGER, currency TEXT, created INTEGER, expires INTEGER, status TEXT, buyer TEXT)");
        }
        store.prepare();
        store.prepare();
        store.insert(listing("aaa", 10));
        assertEquals(500, store.loadActive().get(0).taxBasisPoints());
    }

    @Test void markSoldKeepsTheMaterialAndSalesReadsThemNewestFirst() throws Exception {
        store.insert(listing("a", 10));
        store.insert(listing("b", 20));
        store.insert(listing("c", 30));
        store.insert(listing("d", 40));
        assertTrue(store.sell("a", buyer, "DIAMOND", 100) > 0);
        assertTrue(store.sell("b", buyer, "DIAMOND", 300) > 0);
        assertTrue(store.sell("c", buyer, "STONE", 200) > 0);
        assertEquals(-1, store.sell("a", buyer, "DIAMOND", 400), "only an active listing can be sold");
        List<AuctionService.Sale> sales = store.sales("DIAMOND", "money", 0, 10);
        assertEquals(2, sales.size());
        assertEquals(new AuctionService.Sale(12_345, 16), sales.get(0));
        assertEquals(1, store.sales("DIAMOND", "money", 200, 10).size(), "older sales are left out");
        assertEquals(1, store.sales("DIAMOND", "money", 0, 1).size(), "limit");
        assertTrue(store.sales("DIAMOND", "credits", 0, 10).isEmpty(), "other currency");
        assertTrue(store.sales("GOLD_INGOT", "money", 0, 10).isEmpty());
        assertEquals(List.of("d"), store.loadActive().stream().map(Listing::id).toList());
    }
}
