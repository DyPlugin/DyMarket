package dev.dymarket.auction;

import dev.dymarket.TestMoney;
import dev.dymarket.auction.AuctionService.Outcome;
import dev.dymarket.auction.AuctionService.Result;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyService;
import dev.dymarket.economy.RateLimiter;
import dev.dymarket.economy.Transaction;
import dev.dymarket.economy.TransactionKind;
import dev.dymarket.storage.IoThread;
import dev.dymarket.storage.SqliteStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** The auction house with the real economy and a real database: money and items on disk always agree. */
class AuctionMoneyTest {
    static final Currency MONEY = new Currency("money", "Money", "Money", "$", false, 2, Locale.US, 0, 100_000_000, true, true, "internal");
    static final Logger LOGGER = Logger.getLogger("auction-money-test");

    @TempDir File folder;
    SqliteStore sqlite;
    AuctionStore store;
    IoThread io;
    EconomyService economy;
    AuctionService service;
    final AuctionServiceTest.FakePlatform platform = new AuctionServiceTest.FakePlatform();
    final UUID seller = UUID.randomUUID(), buyer = UUID.randomUUID();
    long clock = 1_000_000;

    @BeforeEach void open() throws Exception {
        LOGGER.setLevel(Level.OFF);
        sqlite = new SqliteStore(new File(folder, "data.db"), LOGGER);
        sqlite.open();
        store = new AuctionStore(sqlite, LOGGER);
        store.prepare();
        io = new IoThread(LOGGER);
        economy = new EconomyService(sqlite, io, new CurrencyRegistry(List.of(MONEY)), LOGGER);
        service = new AuctionService(store, new AuctionModule.EconomyBank(economy), platform, new RateLimiter(() -> clock), economy::currencies,
                () -> clock, LOGGER);
        platform.online.addAll(List.of(seller, buyer));
        economy.set(seller, MONEY, 1_000, null);
        economy.set(buyer, MONEY, 10_000, null);
        assertTrue(economy.flush());
    }

    @AfterEach void close() {
        io.shutdown(() -> { economy.close(); sqlite.close(); });
    }

    private Outcome run(Consumer<Consumer<Outcome>> action) {
        AtomicReference<Outcome> result = new AtomicReference<>();
        action.accept(result::set);
        return result.get();
    }

    private AuctionService.SellRequest request(long fee) {
        return new AuctionService.SellRequest(seller, "Seller", "money", 2_000, 1, 1, "DIAMOND", List.of(), -1, 500, null,
                "DIAMOND"::getBytes, fee, List.of());
    }

    private long count(String sql) throws Exception {
        return TestMoney.onDisk(folder, "SELECT COUNT(*) FROM " + sql);
    }

    @Test void theFeeAndTheListingAreStoredTogether() throws Exception {
        TestMoney.breakTable(sqlite.connection(), "auction_listings", "INSERT");
        assertEquals(Result.STORAGE_ERROR, run(done -> service.list(request(100), done)).result());
        assertEquals(1_000, economy.balance(seller, MONEY));
        assertEquals(11_000, TestMoney.accounts(folder, "money"));
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
        TestMoney.repair(sqlite.connection(), "auction_listings");
        assertEquals(Result.OK, run(done -> service.list(request(100), done)).result());
        assertEquals(10_900, TestMoney.accounts(folder, "money"), "a crash now keeps both the fee and the listing");
        assertEquals(1, count("auction_listings WHERE status = 'ACTIVE'"));
    }

    @Test void aSaleIsOnDiskCompletelyOrNotAtAll() throws Exception {
        Listing listing = run(done -> service.list(request(0), done)).listing();
        TestMoney.breakTable(sqlite.connection(), "collect_box", "INSERT");
        assertEquals(Result.STORAGE_ERROR, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(10_000, economy.balance(buyer, MONEY));
        assertEquals(1_000, economy.balance(seller, MONEY));
        assertEquals(1, count("auction_listings WHERE status = 'ACTIVE'"));
        TestMoney.repair(sqlite.connection(), "collect_box");

        // The item cannot be handed over: the inventory is full, as after a crash right behind the payment.
        platform.full.add(buyer);
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(8_000, economy.balance(buyer, MONEY));
        assertEquals(2_900, economy.balance(seller, MONEY), "5% tax");
        assertEquals(10_900, TestMoney.accounts(folder, "money"), "paid on disk without waiting for the next save");
        assertEquals(1, count("collect_box WHERE owner = '" + buyer + "'"));
        assertEquals(1, count("auction_listings WHERE status = 'SOLD'"));
        platform.full.clear();
        assertEquals(1, run(done -> service.collectAll(buyer, done)).count());
        assertEquals(0, count("collect_box"));
    }

    @Test void rollingBackASaleTakesTheMoneyFromTheSeller() throws Exception {
        Listing listing = run(done -> service.list(request(0), done)).listing();
        run(done -> service.buy(listing.id(), buyer, "Buyer", false, done));
        Transaction sale = sqlite.transactions(buyer, 0, 10).stream().filter(t -> t.kind() == TransactionKind.AH_SALE).findFirst().orElseThrow();
        assertEquals(buyer, sale.from());
        assertEquals(seller, sale.to());
        assertTrue(economy.rollback(sale.id(), false).success());
        assertEquals(9_900, economy.balance(buyer, MONEY));
        assertEquals(1_000, economy.balance(seller, MONEY), "no money appears");
    }

    @Test void cancelAndExpiryKeepTheItemWhenStorageFails() throws Exception {
        Listing listing = run(done -> service.list(request(0), done)).listing();
        TestMoney.breakTable(sqlite.connection(), "collect_box", "INSERT");
        assertEquals(Result.STORAGE_ERROR, run(done -> service.cancel(listing.id(), seller, false, done)).result());
        assertEquals(1, count("auction_listings WHERE status = 'ACTIVE'"));
        clock += service.settings().durationMillis() + 1;
        assertEquals(0, service.sweep());
        TestMoney.repair(sqlite.connection(), "collect_box");
        assertEquals(1, service.sweep());
        assertEquals(1, count("collect_box WHERE reason = 'EXPIRED' AND price = 2000"));
        assertEquals(0, count("auction_listings WHERE status = 'ACTIVE'"));
    }

    @Test void relistingWithAFeeIsOneStep() throws Exception {
        store.insert(new Listing("900", seller, "Seller", "DIAMOND".getBytes(), 1, 2_000, "money", 1, 2, 500, ListingStatus.ACTIVE, null));
        long id = store.transitionToCollect("900", ListingStatus.EXPIRED, seller, CollectEntry.EXPIRED, 3);
        CollectEntry entry = store.collectEntry(id, seller);
        TestMoney.breakTable(sqlite.connection(), "collect_box", "DELETE");
        assertEquals(Result.STORAGE_ERROR, run(done -> service.relist(request(100), entry, done)).result());
        assertEquals(1_000, economy.balance(seller, MONEY));
        assertEquals(0, count("auction_listings WHERE status = 'ACTIVE'"));
        assertEquals(1, count("collect_box"));
        TestMoney.repair(sqlite.connection(), "collect_box");
        assertEquals(Result.OK, run(done -> service.relist(request(100), entry, done)).result());
        assertEquals(900, economy.balance(seller, MONEY));
        assertEquals(1, count("auction_listings WHERE status = 'ACTIVE'"));
        assertEquals(0, count("collect_box"));
    }

    @Test void aMergeMovesMoneyListingsAndBoxTogether() throws Exception {
        run(done -> service.list(request(0), done));
        store.addCollect(seller, new byte[] {1, 2}, CollectEntry.EXPIRED, 1);
        TestMoney.breakTable(sqlite.connection(), "collect_box", "UPDATE");
        assertThrows(java.sql.SQLException.class, () -> economy.merge(seller, buyer, () -> sqlite.mergeOwnership(seller, buyer, "Buyer")));
        assertEquals(1_000, economy.balance(seller, MONEY));
        assertEquals(10_000, economy.balance(buyer, MONEY));
        assertEquals(1, count("auction_listings WHERE seller = '" + seller + "'"));
        TestMoney.repair(sqlite.connection(), "collect_box");
        assertTrue(economy.merge(seller, buyer, () -> sqlite.mergeOwnership(seller, buyer, "Buyer")).success());
        assertEquals(11_000, TestMoney.onDisk(folder, "SELECT balance FROM accounts WHERE uuid = '" + buyer + "'"));
        assertEquals(0, TestMoney.onDisk(folder, "SELECT balance FROM accounts WHERE uuid = '" + seller + "'"));
        assertEquals(1, count("auction_listings WHERE seller = '" + buyer + "'"));
        assertEquals(1, count("collect_box WHERE owner = '" + buyer + "'"));
    }
}
