package dev.dymarket.auction;

import dev.dymarket.auction.AuctionService.Given;
import dev.dymarket.auction.AuctionService.Outcome;
import dev.dymarket.auction.AuctionService.Result;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.RateLimiter;
import dev.dymarket.economy.TransactionResult;
import dev.dymarket.economy.TransactionResult.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** The auction state machine with storage, money, threads and inventories faked in memory. */
class AuctionServiceTest {
    static final Currency MONEY = new Currency("money", "Money", "Money", "$", false, 2, Locale.US, 0, 100_000_000, true, true, "internal");
    static final Currency CREDITS = new Currency("credits", "Credit", "Credits", "C", true, 0, Locale.US, 0, 1_000_000, true, false, "internal");
    static final Currency GEMS = new Currency("gems", "Gem", "Gems", "G", true, 0, Locale.US, 0, 1_000_000, true, false, "internal");

    /** Listings and collection boxes in maps; {@code failInsert} and {@code failCollect} simulate a broken disk. */
    static final class FakeStore implements AuctionService.Storage {
        final Map<String, ListingStatus> status = new HashMap<>();
        final Map<String, byte[]> items = new HashMap<>();
        final Map<String, UUID> buyers = new HashMap<>();
        final Map<Long, CollectEntry> collect = new LinkedHashMap<>();
        long nextId = 1;
        final Map<String, Long> prices = new HashMap<>();
        boolean failInsert, failCollect, failPrice, failSell, failDelete;
        final Map<String, String> soldMaterial = new HashMap<>();
        final List<AuctionService.Sale> sales = new ArrayList<>();

        /** One database transaction: an exception puts everything back. */
        void transaction(dev.dymarket.economy.EconomyStore.Work work) throws Exception {
            Map<String, ListingStatus> oldStatus = new HashMap<>(status);
            Map<Long, CollectEntry> oldCollect = new LinkedHashMap<>(collect);
            try {
                work.run();
            } catch (Exception failure) {
                status.clear();
                status.putAll(oldStatus);
                collect.clear();
                collect.putAll(oldCollect);
                throw failure;
            }
        }

        @Override public long sell(String id, UUID buyer, String material, long time) throws Exception {
            if (failSell) throw new java.sql.SQLException("disk full");
            if (!transition(id, ListingStatus.ACTIVE, ListingStatus.SOLD, buyer)) return -1;
            soldMaterial.put(id, material);
            return addCollect(buyer, items.get(id), CollectEntry.PURCHASE, time);
        }

        @Override public List<AuctionService.Sale> sales(String material, String currency, long since, int limit) { return sales; }

        @Override public List<Listing> loadActive() { return List.of(); }

        @Override public void insert(Listing listing) throws Exception {
            if (failInsert) throw new java.sql.SQLException("disk full");
            status.put(listing.id(), listing.status());
            items.put(listing.id(), listing.item());
        }

        private boolean transition(String id, ListingStatus from, ListingStatus to, UUID buyer) {
            if (status.get(id) != from) return false;
            status.put(id, to);
            buyers.put(id, buyer);
            return true;
        }

        @Override public long transitionToCollect(String id, ListingStatus to, UUID owner, String reason, long timestamp) throws Exception {
            if (failCollect) throw new java.sql.SQLException("disk full");
            if (!transition(id, ListingStatus.ACTIVE, to, null)) return -1;
            return addCollect(owner, items.get(id), reason, timestamp);
        }

        @Override public boolean updatePrice(String id, long price) throws Exception {
            if (failPrice) throw new java.sql.SQLException("disk full");
            if (status.get(id) != ListingStatus.ACTIVE) return false;
            prices.put(id, price);
            return true;
        }

        @Override public long addCollect(UUID owner, byte[] item, String reason, long timestamp) throws Exception {
            if (failCollect) throw new java.sql.SQLException("disk full");
            long id = nextId++;
            collect.put(id, new CollectEntry(id, owner, item, reason, timestamp));
            return id;
        }

        @Override public List<CollectEntry> collectBox(UUID owner) {
            return collect.values().stream().filter(entry -> entry.owner().equals(owner)).toList();
        }

        @Override public int collectCount(UUID owner) { return collectBox(owner).size(); }

        @Override public CollectEntry collectEntry(long id, UUID owner) {
            CollectEntry entry = collect.get(id);
            return entry == null || !entry.owner().equals(owner) ? null : entry;
        }

        @Override public boolean deleteCollect(long id) throws Exception {
            if (failDelete) throw new java.sql.SQLException("disk full");
            return collect.remove(id) != null;
        }

        @Override public void collectReason(long id, String reason) {
            collect.computeIfPresent(id, (key, old) -> new CollectEntry(id, old.owner(), old.item(), reason, old.timestamp(), old.price(), old.currency()));
        }

        List<String> reasons(UUID owner) {
            return collectBox(owner).stream().map(CollectEntry::reason).toList();
        }
    }

    /** Balances per player; {@code failCredit} means the seller cannot take the money. */
    static final class FakeBank implements AuctionService.Bank {
        final Map<UUID, Long> balances = new HashMap<>();
        final FakeStore store;
        long taxSink;
        boolean failCredit;

        FakeBank(FakeStore store) { this.store = store; }

        long balance(UUID id) { return balances.getOrDefault(id, 0L); }

        @Override public TransactionResult purchase(UUID buyer, UUID seller, Currency currency, long price, long tax, String note,
                                                    dev.dymarket.economy.EconomyStore.Work work) throws Exception {
            if (balance(buyer) < price) return TransactionResult.of(Status.INSUFFICIENT_FUNDS, balance(buyer));
            if (failCredit) return TransactionResult.of(Status.MAX_BALANCE, balance(seller));
            store.transaction(work);
            balances.put(buyer, balance(buyer) - price);
            balances.put(seller, balance(seller) + price - tax);
            taxSink += tax;
            return TransactionResult.success(balance(buyer), List.of());
        }

        @Override public TransactionResult fee(UUID seller, Currency currency, long amount, String note,
                                               dev.dymarket.economy.EconomyStore.Work work) throws Exception {
            if (balance(seller) < amount) return TransactionResult.of(Status.INSUFFICIENT_FUNDS, balance(seller));
            store.transaction(work);
            balances.put(seller, balance(seller) - amount);
            taxSink += amount;
            return TransactionResult.success(balance(seller), List.of());
        }
    }

    /** Runs everything at once on the test thread; players in {@code full} have no inventory space. */
    static final class FakePlatform implements AuctionService.Platform {
        final Set<UUID> online = new HashSet<>();
        final Set<UUID> full = new HashSet<>();
        final Map<UUID, List<String>> inventories = new HashMap<>();
        final List<String> notices = new ArrayList<>();
        final List<String> broadcasts = new ArrayList<>();
        final List<Listing> expired = new ArrayList<>();
        boolean allowList = true, allowPurchase = true, allowCancel = true;

        @Override public void io(Runnable task) { task.run(); }

        @Override public void onPlayer(UUID player, Runnable task, Runnable offline) {
            if (online.contains(player)) task.run();
            else offline.run();
        }

        @Override public Given give(UUID player, byte[] item) {
            if (new String(item).startsWith("NEWER")) return Given.UNREADABLE;
            if (full.contains(player)) return Given.FULL;
            inventories.computeIfAbsent(player, id -> new ArrayList<>()).add(new String(item));
            return Given.DONE;
        }

        /** What the player's own file holds, as after a crash. */
        final Map<UUID, List<String>> saved = new HashMap<>();
        Runnable onSave = () -> { };

        @Override public void save(UUID player) {
            saved.put(player, List.copyOf(inventory(player)));
            onSave.run();
        }

        @Override public void notify(UUID player, String key, Map<String, String> values, boolean keep) {
            notices.add(player + " " + key);
        }

        @Override public void broadcast(String key, Map<String, String> values) { broadcasts.add(key + " " + values.get("{player}")); }

        @Override public void describe(Listing listing) {
            String name = new String(listing.item());
            listing.describe(name, name, name.toLowerCase(Locale.ROOT));
        }

        @Override public boolean callList(AuctionService.SellRequest request) { return allowList; }
        @Override public boolean callPurchase(Listing listing, UUID buyer) { return allowPurchase; }
        @Override public boolean callCancel(Listing listing, UUID actor, boolean admin) { return allowCancel; }
        @Override public void callExpire(Listing listing) { expired.add(listing); }

        List<String> inventory(UUID player) { return inventories.getOrDefault(player, List.of()); }
    }

    final FakeStore store = new FakeStore();
    final FakeBank bank = new FakeBank(store);
    final FakePlatform platform = new FakePlatform();
    final AtomicLong clock = new AtomicLong(1_000_000L);
    final AuctionService service = new AuctionService(store, bank, platform, new RateLimiter(clock::get),
            () -> new CurrencyRegistry(List.of(MONEY, CREDITS, GEMS)), clock::get, Logger.getLogger("test"));
    final UUID seller = UUID.randomUUID(), buyer = UUID.randomUUID(), other = UUID.randomUUID();
    /** Items handed out by the fake hand, so tests can tell whether the hand was emptied. */
    final AtomicInteger taken = new AtomicInteger();

    @BeforeEach void setUp() {
        platform.online.addAll(List.of(seller, buyer, other));
        bank.balances.put(buyer, 100_000L);
        bank.balances.put(other, 100_000L);
    }

    private AuctionService.SellRequest request(String material, long price, int limit) {
        return request(material, price, limit, "money", List.of());
    }

    private AuctionService.SellRequest request(String material, long price, int limit, String currency, List<String> lore) {
        return new AuctionService.SellRequest(seller, "Seller", currency, price, 1, 1, material, lore, limit, 500, null, () -> {
            taken.incrementAndGet();
            return material.getBytes();
        });
    }

    private Outcome run(java.util.function.Consumer<java.util.function.Consumer<Outcome>> action) {
        AtomicReference<Outcome> result = new AtomicReference<>();
        action.accept(result::set);
        assertNotNull(result.get(), "the callback ran");
        return result.get();
    }

    private Listing list(String material, long price) {
        Outcome outcome = run(done -> service.list(request(material, price, -1), done));
        assertEquals(Result.OK, outcome.result());
        return outcome.listing();
    }

    // ---- listing ------------------------------------------------------------------------------------------------

    @Test void listingTakesTheItemAndStoresIt() {
        Listing listing = list("DIAMOND", 1_000);
        assertEquals(1, taken.get());
        assertEquals(ListingStatus.ACTIVE, store.status.get(listing.id()));
        assertSame(listing, service.get(listing.id()));
        assertSame(listing, service.get(listing.id().toUpperCase(Locale.ROOT)), "ids ignore case");
        assertEquals(clock.get() + service.settings().durationMillis(), listing.expires());
        assertEquals(500, listing.taxBasisPoints());
        assertEquals(1, service.count(seller));
    }

    @Test void limitBlacklistLoreCurrencyAndPriceRefusalsKeepTheItem() {
        service.settings(new AuctionService.Settings(3_600_000L, 5, 1, 1000, 7, "money", List.of("money", "credits"),
                Set.of("BEDROCK"), List.of("soulbound"), true, false, 20));
        list("DIAMOND", 1_000);
        taken.set(0);
        assertEquals(Result.LIMIT_REACHED, run(done -> service.list(request("DIAMOND", 1_000, 1), done)).result());
        assertEquals(Result.BLACKLISTED, run(done -> service.list(request("bedrock", 1_000, -1), done)).result());
        assertEquals(Result.LORE_BLOCKED, run(done -> service.list(request("STICK", 1_000, -1, "money", List.of("Kept on death: SOULBOUND")), done)).result());
        assertEquals(Result.CURRENCY_NOT_ALLOWED, run(done -> service.list(request("STICK", 10, -1, "gems", List.of()), done)).result());
        assertEquals(Result.UNKNOWN_CURRENCY, run(done -> service.list(request("STICK", 10, -1, "coins", List.of()), done)).result());
        assertEquals(Result.PRICE_TOO_LOW, run(done -> service.list(request("STICK", 50, -1), done)).result(), "min 1.00 is 100 minor");
        assertEquals(Result.PRICE_TOO_HIGH, run(done -> service.list(request("STICK", 100_001, -1), done)).result(), "max 1000.00");
        assertEquals(0, taken.get(), "no refused request touched the hand");
        assertEquals(1, service.activeCount());
    }

    @Test void aCancelledListEventKeepsTheItem() {
        platform.allowList = false;
        assertEquals(Result.CANCELLED, run(done -> service.list(request("DIAMOND", 1_000, -1), done)).result());
        assertEquals(0, taken.get());
    }

    @Test void aStorageFailureGivesTheItemBack() {
        store.failInsert = true;
        Outcome outcome = run(done -> service.list(request("DIAMOND", 1_000, -1), done));
        assertEquals(Result.STORAGE_ERROR, outcome.result());
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
        assertEquals(0, service.activeCount());
        assertEquals(0, service.count(seller));
    }

    // ---- buying -------------------------------------------------------------------------------------------------

    @Test void buyingPaysTheSellerMinusTaxAndDeliversTheItem() {
        Listing listing = list("DIAMOND", 1_000);
        Outcome outcome = run(done -> service.buy(listing.id(), buyer, "Buyer", false, done));
        assertEquals(Result.OK, outcome.result());
        assertEquals(99_000, bank.balance(buyer));
        assertEquals(950, bank.balance(seller), "5% tax");
        assertEquals(50, bank.taxSink, "the tax leaves the economy");
        assertEquals(ListingStatus.SOLD, store.status.get(listing.id()));
        assertEquals(buyer, store.buyers.get(listing.id()));
        assertEquals(ListingStatus.SOLD, listing.status());
        assertEquals(List.of("DIAMOND"), platform.inventory(buyer));
        assertTrue(platform.notices.contains(seller + " auction.sold"));
        assertNull(service.get(listing.id()));
        assertTrue(platform.broadcasts.isEmpty(), "broadcast-sales is off by default");
    }

    @Test void buyingASoldListingFails() {
        Listing listing = list("DIAMOND", 1_000);
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        Outcome second = run(done -> service.buy(listing.id(), other, "Other", false, done));
        assertEquals(Result.NOT_FOUND, second.result());
        assertEquals(100_000, bank.balance(other), "the second buyer paid nothing");
        assertEquals(List.of("DIAMOND"), platform.inventory(buyer));
        assertTrue(platform.inventory(other).isEmpty());
    }

    @Test void storageHasTheFinalWordOnASale() {
        Listing listing = list("DIAMOND", 1_000);
        store.status.put(listing.id(), ListingStatus.SOLD);
        assertEquals(Result.NOT_AVAILABLE, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(100_000, bank.balance(buyer), "nothing charged");
        assertTrue(platform.inventory(buyer).isEmpty());
    }

    @Test void aFailedSellerCreditRefundsTheBuyerAndKeepsTheListing() {
        Listing listing = list("DIAMOND", 1_000);
        bank.failCredit = true;
        Outcome outcome = run(done -> service.buy(listing.id(), buyer, "Buyer", false, done));
        assertEquals(Result.PAYMENT_FAILED, outcome.result());
        assertEquals(Status.MAX_BALANCE, outcome.payment().status());
        assertEquals(100_000, bank.balance(buyer), "refunded");
        assertEquals(0, bank.balance(seller));
        assertEquals(ListingStatus.ACTIVE, listing.status());
        assertEquals(ListingStatus.ACTIVE, store.status.get(listing.id()));
        assertSame(listing, service.get(listing.id()), "back on sale");
        assertTrue(platform.inventory(buyer).isEmpty(), "no item without payment");
        bank.failCredit = false;
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
    }

    @Test void notEnoughMoneyKeepsTheListing() {
        Listing listing = list("DIAMOND", 1_000);
        bank.balances.put(buyer, 999L);
        Outcome outcome = run(done -> service.buy(listing.id(), buyer, "Buyer", false, done));
        assertEquals(Result.PAYMENT_FAILED, outcome.result());
        assertEquals(Status.INSUFFICIENT_FUNDS, outcome.payment().status());
        assertEquals(ListingStatus.ACTIVE, store.status.get(listing.id()));
        assertSame(listing, service.get(listing.id()));
    }

    @Test void aFullInventorySendsThePurchaseToTheCollectionBox() {
        Listing listing = list("DIAMOND", 1_000);
        platform.full.add(buyer);
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertTrue(platform.inventory(buyer).isEmpty());
        assertEquals(List.of(CollectEntry.FULL_INVENTORY), store.reasons(buyer));
        assertTrue(platform.notices.contains(buyer + " auction.delivered-collect"));
    }

    @Test void aBuyerWhoLeftGetsThePurchaseInTheCollectionBox() {
        Listing listing = list("DIAMOND", 1_000);
        platform.online.remove(buyer);
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(List.of(CollectEntry.PURCHASE), store.reasons(buyer));
    }

    @Test void ownListingsRateLimitsAndCancelledPurchases() {
        Listing listing = list("DIAMOND", 1_000);
        assertEquals(Result.OWN_LISTING, run(done -> service.buy(listing.id(), seller, "Seller", false, done)).result());
        platform.allowPurchase = false;
        assertEquals(Result.CANCELLED, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        platform.allowPurchase = true;
        service.settings(new AuctionService.Settings(3_600_000L, 5, 1, 1_000_000, 7, "money", List.of("money"), Set.of(), List.of(),
                true, true, 1));
        Listing second = list("EMERALD", 1_000);
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(Result.RATE_LIMITED, run(done -> service.buy(second.id(), buyer, "Buyer", false, done)).result());
        assertEquals(Result.OK, run(done -> service.buy(second.id(), buyer, "Buyer", true, done)).result(), "bypass permission");
        assertEquals(List.of("auction.sold-broadcast Buyer", "auction.sold-broadcast Buyer"), platform.broadcasts);
    }

    // ---- cancel, remove, expire ---------------------------------------------------------------------------------

    @Test void onlyTheSellerOrAnAdminCancels() {
        Listing listing = list("DIAMOND", 1_000);
        assertEquals(Result.NOT_OWNER, run(done -> service.cancel(listing.id(), buyer, false, done)).result());
        assertEquals(Result.OK, run(done -> service.cancel(listing.id(), seller, false, done)).result());
        assertEquals(ListingStatus.CANCELLED, store.status.get(listing.id()));
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
        assertEquals(Result.NOT_FOUND, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());

        Listing second = list("EMERALD", 1_000);
        platform.full.add(seller);
        assertEquals(Result.OK, run(done -> service.cancel(second.id(), other, true, done)).result(), "admin");
        assertEquals(List.of(CollectEntry.CANCELLED), store.reasons(seller), "full inventory: collection box");
    }

    @Test void removeAndPurgeUseTheCollectionBox() {
        Listing one = list("DIAMOND", 1_000);
        list("EMERALD", 1_000);
        list("GOLD_INGOT", 1_000);
        assertEquals(Result.OK, run(done -> service.remove(one.id(), done)).result());
        Outcome purged = run(done -> service.purge(seller, done));
        assertEquals(2, purged.count());
        assertEquals(List.of(CollectEntry.REMOVED, CollectEntry.REMOVED, CollectEntry.REMOVED), store.reasons(seller));
        assertEquals(0, service.activeCount());
        assertEquals(Result.EMPTY, run(done -> service.purge(seller, done)).result());
    }

    @Test void staffChangePricesOfActiveListingsOnly() {
        Listing listing = list("DIAMOND", 1_000);
        assertEquals(Result.OK, run(done -> service.changePrice(listing.id(), 2_500, done)).result());
        assertEquals(2_500, listing.price());
        assertEquals(2_500L, store.prices.get(listing.id()));
        assertTrue(platform.notices.contains(seller + " auction.price-changed-notice"));
        assertEquals(Result.PRICE_TOO_LOW, run(done -> service.changePrice(listing.id(), 0, done)).result());
        assertEquals(Result.NOT_FOUND, run(done -> service.changePrice("404", 10, done)).result());
        store.failPrice = true;
        assertEquals(Result.STORAGE_ERROR, run(done -> service.changePrice(listing.id(), 9_000, done)).result());
        assertEquals(2_500, listing.price(), "a failed write keeps the old price");
        store.failPrice = false;
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(97_500, bank.balance(buyer), "the buyer pays the new price");
        assertEquals(Result.NOT_FOUND, run(done -> service.changePrice(listing.id(), 10, done)).result(), "a sold listing can no longer change");
    }

    @Test void expiredListingsGoToTheCollectionBox() {
        Listing listing = list("DIAMOND", 1_000);
        clock.addAndGet(service.settings().durationMillis() - 1);
        assertEquals(0, service.sweep());
        clock.addAndGet(1);
        assertEquals(Result.NOT_AVAILABLE, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result(), "expired, not swept yet");
        assertEquals(1, service.sweep());
        assertEquals(ListingStatus.EXPIRED, store.status.get(listing.id()));
        assertEquals(List.of(CollectEntry.EXPIRED), store.reasons(seller));
        assertEquals(List.of(listing), platform.expired);
        assertTrue(platform.notices.contains(seller + " auction.expired"));
        assertEquals(0, service.sweep(), "only once");
        assertEquals(100_000, bank.balance(buyer));
    }

    @Test void aFailedExpiryWriteKeepsTheListingActive() {
        Listing listing = list("DIAMOND", 1_000);
        clock.addAndGet(service.settings().durationMillis());
        store.failCollect = true;
        assertEquals(0, service.sweep());
        assertEquals(ListingStatus.ACTIVE, listing.status());
        assertSame(listing, service.get(listing.id()));
        store.failCollect = false;
        assertEquals(1, service.sweep());
    }

    // ---- collection box ------------------------------------------------------------------------------------------

    @Test void collectingTakesWhatFitsAndKeepsTheRest() throws Exception {
        store.addCollect(seller, "A".getBytes(), CollectEntry.EXPIRED, 1);
        long second = store.addCollect(seller, "B".getBytes(), CollectEntry.CANCELLED, 2);
        assertEquals(Result.OK, run(done -> service.collect(seller, second, done)).result());
        assertEquals(List.of("B"), platform.inventory(seller));
        assertEquals(Result.NOT_FOUND, run(done -> service.collect(seller, second, done)).result());
        assertEquals(Result.NOT_FOUND, run(done -> service.collect(buyer, 1, done)).result(), "someone else's entry");

        platform.full.add(seller);
        Outcome full = run(done -> service.collectAll(seller, done));
        assertEquals(Result.INVENTORY_FULL, full.result());
        assertEquals(1, full.remaining());
        assertEquals(List.of(CollectEntry.EXPIRED), store.reasons(seller), "put back with its reason");

        platform.full.remove(seller);
        Outcome all = run(done -> service.collectAll(seller, done));
        assertEquals(1, all.count());
        assertEquals(List.of("B", "A"), platform.inventory(seller));
        assertEquals(Result.EMPTY, run(done -> service.collectAll(seller, done)).result());
    }

    @Test void mergeMovesListingsInMemory() {
        Listing listing = list("DIAMOND", 1_000);
        service.merged(seller, other, "Other");
        assertEquals(other, listing.seller());
        assertEquals("Other", listing.sellerName());
        assertEquals(1, service.count(other));
        assertEquals(0, service.count(seller));
    }

    @Test void taxIsRoundedDownAndLabelsShowTheAmount() {
        Listing listing = new Listing("abc", seller, "Seller", "X".getBytes(), 3, 999, "money", 0, 1, 250, ListingStatus.ACTIVE, null);
        assertEquals(24, listing.tax(), "2.5% of 999 is 24.975");
        listing.describe("OAK_LOG", "Oak Log", "oak log");
        assertEquals("Oak Log x3", AuctionService.label(listing));
        assertEquals("$9.99", service.values(listing, MONEY).get("{amount}"));
    }

    // ---- 1.2.0 ------------------------------------------------------------------------------------------

    private AuctionService.SellRequest feeRequest(String material, long price, long fee) {
        return new AuctionService.SellRequest(seller, "Seller", "money", price, 1, 1, material, List.of(), -1, 500, null, () -> {
            taken.incrementAndGet();
            return material.getBytes();
        }, fee, List.of());
    }

    @Test void aListingFeeIsTakenFromTheSeller() {
        bank.balances.put(seller, 1_000L);
        Outcome outcome = run(done -> service.list(feeRequest("DIAMOND", 5_000, 250), done));
        assertEquals(Result.OK, outcome.result());
        assertEquals(750L, bank.balance(seller));
        assertEquals(250L, bank.taxSink, "the whole fee leaves the economy");
        assertEquals(1, service.activeCount());
    }

    @Test void aFeeThatCannotBePaidGivesTheItemBack() {
        bank.balances.put(seller, 100L);
        Outcome outcome = run(done -> service.list(feeRequest("DIAMOND", 5_000, 250), done));
        assertEquals(Result.FEE_FAILED, outcome.result());
        assertNotNull(outcome.payment());
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
        assertEquals(100L, bank.balance(seller), "nothing taken");
        assertEquals(0, service.activeCount());
        assertEquals(0, service.count(seller), "the pending slot is released");
    }

    @Test void aStorageFailureRefundsTheFee() {
        bank.balances.put(seller, 1_000L);
        store.failInsert = true;
        Outcome outcome = run(done -> service.list(feeRequest("DIAMOND", 5_000, 250), done));
        assertEquals(Result.STORAGE_ERROR, outcome.result());
        assertEquals(1_000L, bank.balance(seller), "fee refunded");
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
    }

    @Test void aChangedPriceRefusesThePurchaseWithoutCharging() {
        Listing listing = list("DIAMOND", 1_000);
        Outcome outcome = run(done -> service.buy(listing.id(), buyer, "Buyer", false, 900, done));
        assertEquals(Result.PRICE_CHANGED, outcome.result());
        assertEquals(100_000L, bank.balance(buyer));
        assertEquals(ListingStatus.ACTIVE, store.status.get(listing.id()));
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, 1_000, done)).result());
        assertEquals(99_000L, bank.balance(buyer));
        assertEquals("DIAMOND", store.soldMaterial.get(listing.id()), "the material is kept for the price history");
    }

    @Test void priceStatsArePerSingleItem() {
        assertSame(AuctionService.PriceStats.NONE, AuctionService.stats(List.of()));
        AuctionService.PriceStats stats = AuctionService.stats(List.of(new AuctionService.Sale(1_000, 10), new AuctionService.Sale(300, 1),
                new AuctionService.Sale(50, 0)));
        assertEquals(3, stats.sales());
        assertEquals(12, stats.items(), "an amount of 0 counts as one item");
        assertEquals(50, stats.low());
        assertEquals(300, stats.high());
        assertEquals(1_350 / 12, stats.average(), "weighted by item count");

        store.sales.add(new AuctionService.Sale(400, 2));
        AtomicReference<AuctionService.PriceStats> read = new AtomicReference<>();
        service.priceStats("DIAMOND", MONEY, 30, read::set);
        assertEquals(new AuctionService.PriceStats(1, 2, 200, 200, 200), read.get());
    }

    // ---- 1.0.0 ------------------------------------------------------------------------------------------

    @Test void aSaleThatCannotBeStoredChargesNothingAndKeepsTheListing() {
        Listing listing = list("DIAMOND", 1_000);
        store.failSell = true;
        assertEquals(Result.STORAGE_ERROR, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(100_000, bank.balance(buyer));
        assertEquals(0, bank.balance(seller));
        assertTrue(store.reasons(buyer).isEmpty());
        assertSame(listing, service.get(listing.id()), "still on sale");
        store.failSell = false;
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(List.of("DIAMOND"), platform.inventory(buyer));
        assertTrue(store.reasons(buyer).isEmpty(), "the box entry is gone once the item is in the inventory");
    }

    @Test void aHandedOverItemWhoseBoxEntryCannotBeDeletedIsNotGivenTwice() {
        Listing listing = list("DIAMOND", 1_000);
        store.failDelete = true;
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(List.of("DIAMOND"), platform.inventory(buyer));
        assertEquals(1, store.reasons(buyer).size(), "the disk still has it");
        assertEquals(Result.EMPTY, run(done -> service.collectAll(buyer, done)).result(), "blocked until it is deleted");
        store.failDelete = false;
        service.sweep();
        assertTrue(store.reasons(buyer).isEmpty(), "deleted by the next sweep");
        assertEquals(List.of("DIAMOND"), platform.inventory(buyer));
    }

    /** The server may stop right after the save: the player file and the database must not both have the item. */
    @Test void theInventoryIsSavedBeforeTheDatabaseFollows() throws Exception {
        List<Integer> active = new ArrayList<>(), boxes = new ArrayList<>();
        platform.onSave = () -> {
            active.add(service.activeCount());
            boxes.add(store.reasons(buyer).size() + store.reasons(seller).size());
        };
        Listing listing = list("DIAMOND", 1_000);
        assertEquals(List.of(0), active, "the hand is saved empty before the item is on sale");
        assertEquals(Result.OK, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(List.of("DIAMOND"), platform.saved.get(buyer));
        assertEquals(1, boxes.get(1), "the box still has it until the buyer's file has it");
        store.addCollect(seller, "STONE".getBytes(), CollectEntry.EXPIRED, 1);
        store.addCollect(seller, "DIRT".getBytes(), CollectEntry.EXPIRED, 1);
        assertEquals(2, run(done -> service.collectAll(seller, done)).count());
        assertEquals(List.of("STONE", "DIRT"), platform.saved.get(seller));
        assertEquals(3, active.size(), "one save for the whole box");
        platform.full.add(seller);
        store.addCollect(seller, "SAND".getBytes(), CollectEntry.EXPIRED, 1);
        run(done -> service.collectAll(seller, done));
        assertEquals(3, active.size(), "nothing given, nothing to save");
    }

    @Test void anUnreadableItemStaysInTheBoxAndIsNotForSale() throws Exception {
        Listing listing = list("NEWER_ITEM", 1_000);
        listing.unreadable(true);
        assertEquals(Result.UNREADABLE, run(done -> service.buy(listing.id(), buyer, "Buyer", false, done)).result());
        assertEquals(100_000, bank.balance(buyer));
        assertEquals(Result.OK, run(done -> service.cancel(listing.id(), seller, false, done)).result());
        assertEquals(List.of(CollectEntry.CANCELLED), store.reasons(seller), "kept, not deleted");
        assertTrue(platform.notices.contains(seller + " auction.unreadable-kept"));
        store.addCollect(seller, "STONE".getBytes(), CollectEntry.EXPIRED, 1);
        Outcome all = run(done -> service.collectAll(seller, done));
        assertEquals(1, all.count());
        assertEquals(1, all.remaining());
        assertEquals(List.of("STONE"), platform.inventory(seller));
        assertEquals(Result.UNREADABLE, run(done -> service.collectAll(seller, done)).result());
        assertEquals(1, store.reasons(seller).size());
    }

    @Test void anItemIsNeverLostWhenTheDiskRefusesEverything() {
        store.failInsert = store.failCollect = true;
        assertEquals(Result.STORAGE_ERROR, run(done -> service.list(request("DIAMOND", 1_000, -1), done)).result());
        assertEquals(List.of("DIAMOND"), platform.inventory(seller), "back in the inventory");

        platform.full.add(seller);
        assertEquals(Result.STORAGE_ERROR, run(done -> service.list(request("EMERALD", 1_000, -1), done)).result());
        assertTrue(store.reasons(seller).isEmpty());
        store.failCollect = false;
        service.sweep();
        assertEquals(List.of(CollectEntry.CANCELLED), store.reasons(seller), "stored as soon as the disk works again");
        service.sweep();
        assertEquals(1, store.reasons(seller).size(), "once");
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
    }

    private AuctionService.SellRequest relisting(long price, long fee) {
        return new AuctionService.SellRequest(seller, "Seller", "money", price, 1, 1, "DIAMOND", List.of(), -1, 500, null, () -> null, fee, List.of());
    }

    @Test void relistingMovesTheItemFromTheBoxToTheMarket() throws Exception {
        bank.balances.put(seller, 100L);
        long id = store.addCollect(seller, "DIAMOND".getBytes(), CollectEntry.EXPIRED, 1);
        Outcome outcome = run(done -> service.relist(relisting(1_000, 40), store.collect.get(id), done));
        assertEquals(Result.OK, outcome.result());
        assertTrue(store.reasons(seller).isEmpty());
        assertEquals(60, bank.balance(seller), "the fee applies again");
        assertEquals(1, service.activeCount());
        assertEquals(Result.OK, run(done -> service.buy(outcome.listing().id(), buyer, "Buyer", false, done)).result());
        assertEquals(List.of("DIAMOND"), platform.inventory(buyer));
    }

    @Test void aFailedRelistingKeepsTheItemInTheBox() throws Exception {
        long id = store.addCollect(seller, "DIAMOND".getBytes(), CollectEntry.EXPIRED, 1);
        CollectEntry entry = store.collect.get(id);
        assertEquals(Result.FEE_FAILED, run(done -> service.relist(relisting(1_000, 40), entry, done)).result());
        store.failDelete = true;
        assertEquals(Result.STORAGE_ERROR, run(done -> service.relist(relisting(1_000, 0), entry, done)).result());
        store.failDelete = false;
        assertEquals(1, store.reasons(seller).size());
        assertEquals(0, service.activeCount());
        assertFalse(store.status.containsValue(ListingStatus.ACTIVE), "no listing without the item leaving the box");
        assertEquals(Result.OK, run(done -> service.collectAll(seller, done)).result());
        assertEquals(Result.NOT_FOUND, run(done -> service.relist(relisting(1_000, 0), entry, done)).result(), "taken already");
        assertEquals(0, service.activeCount());
        assertEquals(List.of("DIAMOND"), platform.inventory(seller));
    }

    @Test void blacklistedItemsInsideAContainerAreRefused() {
        service.settings(new AuctionService.Settings(3_600_000L, 5, 1, 1_000_000, 7, "money", List.of("money"), Set.of("BEDROCK"), List.of(),
                true, false, 20));
        AuctionService.SellRequest box = new AuctionService.SellRequest(seller, "Seller", "money", 1_000, 1, 1, "SHULKER_BOX", List.of(), -1, 500,
                null, () -> { taken.incrementAndGet(); return new byte[] {1}; }, 0, List.of("STONE", "BEDROCK"));
        assertEquals(Result.BLACKLISTED, run(done -> service.list(box, done)).result());
        assertEquals(0, taken.get());
    }
}
