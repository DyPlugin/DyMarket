package dev.dymarket.estate;

import dev.dymarket.TestMoney;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyService;
import dev.dymarket.estate.EstateService.Outcome;
import dev.dymarket.estate.EstateService.Result;
import dev.dymarket.storage.IoThread;
import dev.dymarket.storage.SqliteStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Estate deals with the real economy and a real database, stopped or broken at each step. */
class EstateMoneyTest {
    static final Currency MONEY = new Currency("money", "Money", "Money", "$", false, 2, Locale.US, 0, 100_000_000, true, true, "internal");
    static final Logger LOGGER = Logger.getLogger("estate-money-test");
    static final long DAY = EstateService.DAY;

    @TempDir File folder;
    SqliteStore sqlite;
    EstateStore store;
    IoThread io;
    EconomyService economy;
    EstateService service;
    final EstateServiceTest.FakePlatform platform = new EstateServiceTest.FakePlatform();
    final EstateServiceTest.FakeClaims claims = new EstateServiceTest.FakeClaims();
    final UUID owner = UUID.randomUUID(), buyer = UUID.randomUUID();
    long clock = 1_000_000;

    @BeforeEach void open() throws Exception {
        LOGGER.setLevel(Level.OFF);
        start();
        economy.set(owner, MONEY, 1_000, null);
        economy.set(buyer, MONEY, 50_000, null);
        assertTrue(economy.flush());
        claims.claim(owner, "Owner", 0, 0);
        claims.claim(owner, "Owner", 1, 0);
    }

    private void start() throws Exception {
        sqlite = new SqliteStore(new File(folder, "data.db"), LOGGER);
        sqlite.open();
        store = new EstateStore(sqlite, LOGGER);
        store.prepare();
        io = new IoThread(LOGGER);
        economy = new EconomyService(sqlite, io, new CurrencyRegistry(List.of(MONEY)), LOGGER);
        service = new EstateService(store, new EstateModule.EconomyBank(economy), platform, claims, economy::currencies, () -> clock, LOGGER);
        service.settings(new EstateService.Settings("money", List.of("money"), 64, 10.0, true, 1.0, 1_000_000.0, true, 1, 90,
                Set.of("build"), DAY, 100, 30 * DAY));
        service.load(store.loadListings(), store.loadLeases());
    }

    /** The process dies: nothing is flushed and nothing in memory survives. */
    private void crash() throws Exception {
        sqlite.close();
        io.shutdown();
        platform.held = null;
        start();
    }

    @AfterEach void close() {
        io.shutdown(() -> { economy.close(); sqlite.close(); });
    }

    private EstateListing list(EstateListing.Type type) {
        AtomicReference<Outcome> result = new AtomicReference<>();
        service.list(new EstateService.ListRequest(owner, "Owner", "world", 0, 0, type, "money", 10_000, type == EstateListing.Type.RENT ? 7 : 0,
                false, -1, 1000), result::set);
        assertEquals(Result.OK, result.get().result());
        return result.get().listing();
    }

    private Outcome buy(EstateListing listing) {
        AtomicReference<Outcome> result = new AtomicReference<>();
        if (listing.type() == EstateListing.Type.SALE) service.buy(listing.id(), buyer, "Buyer", result::set);
        else service.lease(listing.id(), buyer, "Tenant", result::set);
        return result.get();
    }

    private long balance(UUID id) { return economy.balance(id, MONEY); }

    @Test void aFinishedSaleIsOnDisk() throws Exception {
        assertEquals(Result.OK, buy(list(EstateListing.Type.SALE)).result());
        crash();
        assertEquals(40_000, balance(buyer));
        assertEquals(10_000, balance(owner), "1000 + 9000 after 10% tax");
        assertTrue(store.deals().isEmpty());
        assertEquals(buyer, claims.ownerAt(1, 0));
    }

    @Test void aCrashInTheMiddleOfASaleIsRefunded() throws Exception {
        EstateListing listing = list(EstateListing.Type.SALE);
        platform.held = new ArrayList<>();
        buy(listing);
        platform.held.remove(0).run();
        crash();
        assertEquals(40_000, balance(buyer), "charged on disk");
        service.check();
        assertEquals(50_000, balance(buyer));
        assertEquals(1_000, balance(owner));
        assertEquals(owner, claims.ownerAt(0, 0));
        assertEquals(EstateListing.Status.CANCELLED, store.findListing(listing.id()).status());
        crash();
        service.check();
        assertEquals(50_000, balance(buyer), "refunded once");
    }

    @Test void aCrashAfterEveryClaimMovedPaysTheOwner() throws Exception {
        EstateListing listing = list(EstateListing.Type.SALE);
        platform.held = new ArrayList<>();
        buy(listing);
        TestMoney.breakTable(sqlite.connection(), "estate_deals", "DELETE");
        while (!platform.held.isEmpty()) platform.held.remove(0).run();
        assertEquals(1_000, balance(owner), "the owner's pay could not be stored");
        TestMoney.repair(sqlite.connection(), "estate_deals");
        crash();
        service.check();
        assertEquals(10_000, balance(owner));
        assertEquals(40_000, balance(buyer));
        service.check();
        assertEquals(10_000, balance(owner), "paid once");
    }

    @Test void aCrashWhileRentingIsRefunded() throws Exception {
        platform.held = new ArrayList<>();
        buy(list(EstateListing.Type.RENT));
        platform.held.remove(0).run();
        crash();
        service.check();
        assertEquals(50_000, balance(buyer));
        assertEquals(1_000, balance(owner));
        assertNull(claims.trustAt(0, 0, buyer));
        assertTrue(store.loadLeases().isEmpty());
    }

    @Test void rentAndTheNewPeriodAreStoredTogether() throws Exception {
        long start = clock;
        Lease lease = buy(list(EstateListing.Type.RENT)).lease();
        assertEquals(40_000, balance(buyer));
        assertEquals(10_000, balance(owner));
        clock = start + 7 * DAY + 1;
        TestMoney.breakTable(sqlite.connection(), "estate_leases", "UPDATE");
        service.check();
        assertEquals(40_000, balance(buyer), "not charged without the new period");
        assertEquals(10_000, balance(owner));
        TestMoney.repair(sqlite.connection(), "estate_leases");
        service.check();
        crash();
        assertEquals(30_000, balance(buyer));
        assertEquals(19_000, balance(owner));
        assertEquals(start + 14 * DAY, store.findLease(lease.id()).paidUntil(), "paid and extended in the same step");
        service.check();
        assertEquals(30_000, balance(buyer), "not charged again after the crash");
    }

    @Test void theUnusedRentAndTheEndOfTheLeaseAreStoredTogether() throws Exception {
        Lease lease = buy(list(EstateListing.Type.RENT)).lease();
        AtomicReference<Outcome> result = new AtomicReference<>();
        TestMoney.breakTable(sqlite.connection(), "estate_leases", "UPDATE");
        service.unlist(lease.listingId(), owner, false, result::set);
        assertEquals(Result.STORAGE_ERROR, result.get().result());
        assertEquals(40_000, balance(buyer));
        assertEquals(10_000, balance(owner));
        TestMoney.repair(sqlite.connection(), "estate_leases");
        service.unlist(lease.listingId(), owner, false, result::set);
        assertEquals(Result.OK, result.get().result());
        crash();
        assertEquals(50_000, balance(buyer));
        assertEquals(0, balance(owner));
        assertEquals(Lease.Status.ENDED, store.findLease(lease.id()).status());
    }
}
