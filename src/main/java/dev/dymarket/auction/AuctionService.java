package dev.dymarket.auction;

import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyFormat;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyStore;
import dev.dymarket.economy.RateLimiter;
import dev.dymarket.economy.TransactionResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The auction house rules, free of server classes so they can be tested on their own.
 *
 * <p>Threads: {@link #list}, {@link #buy}, {@link #cancel} and the collection-box methods are called on the acting
 * player's own thread (the region thread on Folia). Every storage step runs through {@link Platform#io} on
 * DyMarket-IO; items are handed to players through {@link Platform#onPlayer}. A listing's status only changes while
 * holding the listing's monitor, and storage applies each change only when the stored status still matches, so
 * an item can be sold, cancelled or expired only once.
 *
 * <p>An item is always in one place on disk. When a listing ends, its item moves to a collection box in the same
 * database transaction (for a sale also with the payment), and the box entry is deleted after the item is in the
 * player's inventory. A stop or crash in between leaves the item in the box.
 */
public final class AuctionService {
    public enum Result {
        OK, CURRENCY_NOT_ALLOWED, UNKNOWN_CURRENCY, PRICE_TOO_LOW, PRICE_TOO_HIGH, EMPTY_HAND, INVALID_AMOUNT, BLACKLISTED,
        LORE_BLOCKED, LIMIT_REACHED, CANCELLED, STORAGE_ERROR, NOT_FOUND, NOT_AVAILABLE, OWN_LISTING, NOT_OWNER,
        RATE_LIMITED, PAYMENT_FAILED, EMPTY, INVENTORY_FULL, PRICE_CHANGED, FEE_FAILED, UNREADABLE
    }

    /** What happened; {@code payment} is set for {@code PAYMENT_FAILED} and {@code FEE_FAILED}, the counts for the collection box and purge. */
    public record Outcome(Result result, Listing listing, TransactionResult payment, int count, int remaining) {
        public static Outcome of(Result result) {
            return new Outcome(result, null, null, 0, 0);
        }

        public static Outcome of(Result result, Listing listing) {
            return new Outcome(result, listing, null, 0, 0);
        }

        public boolean ok() {
            return result == Result.OK;
        }
    }

    /** Storage of listings and the collection box. Every method runs on the DyMarket-IO thread. */
    public interface Storage {
        List<Listing> loadActive() throws Exception;

        void insert(Listing listing) throws Exception;

        /**
         * In one database transaction: ACTIVE to {@code to}, and the item with its last price into {@code owner}'s
         * collection box. Returns the box entry's id, or -1 when the listing was not active.
         */
        long transitionToCollect(String id, ListingStatus to, UUID owner, String reason, long timestamp) throws Exception;

        /**
         * In one database transaction: ACTIVE to SOLD with the buyer, material and sale time (for {@code /ah prices}),
         * and the item into the buyer's collection box. Returns the box entry's id, or -1 when it was not active.
         */
        long sell(String id, UUID buyer, String material, long time) throws Exception;

        /** Recent sales of a material in a currency since {@code since}, newest first, at most {@code limit}. */
        default List<Sale> sales(String material, String currency, long since, int limit) throws Exception {
            return List.of();
        }

        /** Sets a new price only while the listing is still active; false when it is not. */
        boolean updatePrice(String id, long price) throws Exception;

        long addCollect(UUID owner, byte[] item, String reason, long timestamp) throws Exception;

        List<CollectEntry> collectBox(UUID owner) throws Exception;

        int collectCount(UUID owner) throws Exception;

        /** One entry of the owner's box, or null when it is gone. */
        CollectEntry collectEntry(long id, UUID owner) throws Exception;

        /** Deletes an entry whose item was handed over; false when it was gone already. */
        boolean deleteCollect(long id) throws Exception;

        void collectReason(long id, String reason) throws Exception;
    }

    /**
     * Money for purchases (the economy core). Called on DyMarket-IO. The payment and {@code work} are stored in one
     * database transaction; a refused payment does not run {@code work}, and an exception means nothing changed.
     */
    public interface Bank {
        /** The buyer pays {@code price}; the seller gets it minus {@code tax}, which leaves the economy. */
        TransactionResult purchase(UUID buyer, UUID seller, Currency currency, long price, long tax, String note, EconomyStore.Work work)
                throws Exception;

        /** Takes the listing fee (may be 0) from the seller; all of it leaves the economy. */
        TransactionResult fee(UUID seller, Currency currency, long amount, String note, EconomyStore.Work work) throws Exception;
    }

    /** Sales of one kind of item: how many, and the price per single item (lowest, average, highest) in minor units. */
    public record PriceStats(int sales, int items, long low, long average, long high) {
        public static final PriceStats NONE = new PriceStats(0, 0, 0, 0, 0);
    }

    /** A sold listing for {@link #stats}: its price and how many items it held. */
    public record Sale(long price, int amount) { }

    /** What became of an item that should go into an inventory; it was handed over only for {@code DONE}. */
    public enum Given { DONE, FULL, UNREADABLE, GONE }

    /** Everything that needs the server: threads, inventories, messages and API events. */
    public interface Platform {
        void io(Runnable task);

        /** Runs on the player's own thread, or {@code offline} (on any thread) when the player is not online. */
        void onPlayer(UUID player, Runnable task, Runnable offline);

        /** On the player's thread: adds the whole item or nothing. */
        Given give(UUID player, byte[] item);

        /**
         * On the player's thread, after items left or entered the inventory and before the database follows: writes the
         * player's own file. Without it a server crash would bring back the inventory from the last autosave, with an
         * item that is also on sale or without one that already left the box.
         */
        void save(UUID player);

        /** Tells a player something; with {@code keep}, an offline player is told on the next join. */
        void notify(UUID player, String key, Map<String, String> values, boolean keep);

        void broadcast(String key, Map<String, String> values);

        /** Fills the listing's display data (material, name, search text) from its item bytes. */
        void describe(Listing listing);

        boolean callList(SellRequest request);

        boolean callPurchase(Listing listing, UUID buyer);

        boolean callCancel(Listing listing, UUID actor, boolean admin);

        void callExpire(Listing listing);
    }

    /** The auction settings in effect; prices are in major units of the listing currency. */
    public record Settings(long durationMillis, double taxPercent, double minPrice, double maxPrice, int maxListings,
                           String defaultCurrency, List<String> allowedCurrencies, Set<String> blacklist, List<String> loreBlocks,
                           boolean confirmPurchase, boolean broadcastSales, int buyPerMinute) {
        public static Settings defaults() {
            return new Settings(48L * 3_600_000L, 5.0, 1.0, 100_000_000.0, 7, "money", List.of("money", "credits"),
                    Set.of(), List.of(), true, false, 20);
        }
    }

    /**
     * A request to list the item in the seller's main hand. {@code take} runs on the seller's thread and removes
     * {@code amount} items from the hand, returning their bytes (null when the hand changed). {@code limit} below
     * zero means no limit. {@code preview} is the item for API events. {@code contents} are the materials inside a
     * shulker box or bundle when {@code auction.check-containers} is on.
     */
    public record SellRequest(UUID seller, String sellerName, String currency, long price, int amount, int handAmount,
                              String material, List<String> lore, int limit, int taxBasisPoints, Object preview,
                              Supplier<byte[]> take, long fee, List<String> contents) {
        /** A request without a listing fee and without items inside the item. */
        public SellRequest(UUID seller, String sellerName, String currency, long price, int amount, int handAmount, String material,
                           List<String> lore, int limit, int taxBasisPoints, Object preview, Supplier<byte[]> take) {
            this(seller, sellerName, currency, price, amount, handAmount, material, lore, limit, taxBasisPoints, preview, take, 0, List.of());
        }
    }

    private final java.util.concurrent.atomic.AtomicLong lastId = new java.util.concurrent.atomic.AtomicLong();

    private final Storage storage;
    private final Bank bank;
    private final Platform platform;
    private final RateLimiter rateLimiter;
    private final LongSupplier clock;
    private final Logger logger;
    private final Supplier<CurrencyRegistry> currencies;
    private volatile Settings settings = Settings.defaults();
    private final Map<String, Listing> listings = new ConcurrentHashMap<>();
    /** Listings taken from a hand but not yet stored, so the limit counts them. */
    private final Map<UUID, AtomicInteger> pending = new ConcurrentHashMap<>();
    /** Collection box entries on their way into an inventory or back on sale, so nobody can take them a second time. */
    private final Set<Long> handing = ConcurrentHashMap.newKeySet();
    /** Entries that were handed over but could not be deleted yet; they stay blocked until {@link #retry} deletes them. */
    private final Set<Long> delivered = ConcurrentHashMap.newKeySet();
    /** Items that belong into a collection box while storage refused them. */
    private final Map<CollectEntry, Listing> homeless = new ConcurrentHashMap<>();

    public AuctionService(Storage storage, Bank bank, Platform platform, RateLimiter rateLimiter, Supplier<CurrencyRegistry> currencies,
                          LongSupplier clock, Logger logger) {
        this.storage = storage;
        this.bank = bank;
        this.platform = platform;
        this.rateLimiter = rateLimiter;
        this.currencies = currencies;
        this.clock = clock;
        this.logger = logger;
    }

    public Settings settings() { return settings; }
    public void settings(Settings settings) { this.settings = settings; }
    public long now() { return clock.getAsLong(); }

    /** Replaces the active listings in memory (start-up). Runs on DyMarket-IO. */
    public void load(List<Listing> active) {
        listings.clear();
        for (Listing listing : active) if (listing.status() == ListingStatus.ACTIVE) listings.put(listing.id(), listing);
    }

    // ---- queries (memory only, any thread) ------------------------------------------------------------------

    public Listing get(String id) {
        return id == null ? null : listings.get(id.toLowerCase(Locale.ROOT));
    }

    public List<Listing> active() {
        return new ArrayList<>(listings.values());
    }

    public List<Listing> bySeller(UUID seller) {
        List<Listing> list = new ArrayList<>();
        for (Listing listing : listings.values()) if (listing.seller().equals(seller)) list.add(listing);
        return list;
    }

    public int activeCount() {
        return listings.size();
    }

    /** Active listings of the seller plus those being stored right now. */
    public int count(UUID seller) {
        AtomicInteger waiting = pending.get(seller);
        return bySeller(seller).size() + (waiting == null ? 0 : waiting.get());
    }

    // ---- listing ----------------------------------------------------------------------------------------------

    /** Checks a request without changing anything. */
    public Result check(SellRequest request) {
        Settings current = settings;
        if (request.material() == null || request.handAmount() <= 0) return Result.EMPTY_HAND;
        if (request.amount() <= 0 || request.amount() > request.handAmount()) return Result.INVALID_AMOUNT;
        Currency currency = currencies.get().get(request.currency());
        if (currency == null) return Result.UNKNOWN_CURRENCY;
        if (!current.allowedCurrencies().contains(currency.id())) return Result.CURRENCY_NOT_ALLOWED;
        if (request.price() < minPrice(currency)) return Result.PRICE_TOO_LOW;
        if (request.price() > maxPrice(currency)) return Result.PRICE_TOO_HIGH;
        if (current.blacklist().contains(request.material().toUpperCase(Locale.ROOT))) return Result.BLACKLISTED;
        for (String inside : request.contents()) if (current.blacklist().contains(inside.toUpperCase(Locale.ROOT))) return Result.BLACKLISTED;
        for (String line : request.lore()) {
            String folded = line.toLowerCase(Locale.ROOT);
            for (String blocked : current.loreBlocks())
                if (!blocked.isEmpty() && folded.contains(blocked.toLowerCase(Locale.ROOT))) return Result.LORE_BLOCKED;
        }
        if (request.limit() >= 0 && count(request.seller()) >= request.limit()) return Result.LIMIT_REACHED;
        return Result.OK;
    }

    public long minPrice(Currency currency) {
        return Math.max(1, currency.toMinor(settings.minPrice()));
    }

    public long maxPrice(Currency currency) {
        return Math.min(currency.maxBalance(), currency.toMinor(settings.maxPrice()));
    }

    /**
     * Lists the item in the seller's hand. Runs on the seller's thread: the item leaves the hand before anything is
     * stored. The listing fee and the listing are stored together; when that fails the item goes back.
     */
    public void list(SellRequest request, Consumer<Outcome> done) {
        if (!allowed(request, done)) return;
        byte[] item = request.take().get();
        if (item == null) {
            done.accept(Outcome.of(Result.EMPTY_HAND));
            return;
        }
        platform.save(request.seller());
        store(request, item, () -> { }, outcome -> {
            if (!outcome.ok()) handBack(request.seller(), item, outcome.listing());
            done.accept(outcome);
        });
    }

    /**
     * Puts an item from the seller's collection box back on sale. The fee, the new listing and the removal from the
     * box are one database transaction, so the item is either in the box or on sale. {@code request.take} is not used.
     */
    public void relist(SellRequest request, CollectEntry entry, Consumer<Outcome> done) {
        if (!allowed(request, done)) return;
        if (!handing.add(entry.id())) {
            done.accept(Outcome.of(Result.NOT_FOUND));
            return;
        }
        store(request, entry.item(), () -> {
            if (!storage.deleteCollect(entry.id())) throw new EconomyStore.Superseded("collection box entry " + entry.id() + " is gone");
        }, outcome -> {
            handing.remove(entry.id());
            done.accept(outcome);
        });
    }

    private boolean allowed(SellRequest request, Consumer<Outcome> done) {
        Result problem = check(request);
        if (problem == Result.OK && !platform.callList(request)) problem = Result.CANCELLED;
        if (problem != Result.OK) done.accept(Outcome.of(problem));
        return problem == Result.OK;
    }

    /** Takes the fee and stores the listing with {@code work}, then puts it on sale. The outcome comes on DyMarket-IO. */
    private void store(SellRequest request, byte[] item, EconomyStore.Work work, Consumer<Outcome> done) {
        long now = clock.getAsLong();
        Listing listing = new Listing(newId(), request.seller(), request.sellerName(), item, request.amount(), request.price(),
                request.currency(), now, now + settings.durationMillis(), request.taxBasisPoints(), ListingStatus.ACTIVE, null);
        platform.describe(listing);
        AtomicInteger waiting = pending.computeIfAbsent(request.seller(), id -> new AtomicInteger());
        waiting.incrementAndGet();
        Currency currency = currencies.get().get(request.currency());
        platform.io(() -> {
            Outcome outcome;
            try {
                TransactionResult paid = bank.fee(request.seller(), currency, request.fee(), "auction fee " + listing.id(), () -> {
                    storage.insert(listing);
                    work.run();
                });
                outcome = paid.success() ? Outcome.of(Result.OK, listing) : new Outcome(Result.FEE_FAILED, listing, paid, 0, 0);
            } catch (EconomyStore.Superseded gone) {
                outcome = Outcome.of(Result.NOT_FOUND, listing);
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not store auction listing " + listing.id() + " of " + listing.sellerName(), failure);
                outcome = Outcome.of(Result.STORAGE_ERROR, listing);
            }
            if (outcome.ok()) listings.put(listing.id(), listing);
            else listing.status(ListingStatus.CANCELLED);
            waiting.decrementAndGet();
            done.accept(outcome);
        });
    }

    /** The item of a listing that never went on sale goes back to the seller, through the collection box. IO thread. */
    private void handBack(UUID seller, byte[] item, Listing listing) {
        CollectEntry entry = toCollect(seller, item, CollectEntry.CANCELLED, listing);
        if (entry != null) {
            handOver(entry, "auction.returned-collect", values(listing, currencies.get().get(listing.currency())));
            return;
        }
        // The disk refuses writes: the hand is the only place left while the seller is online.
        CollectEntry waiting = new CollectEntry(-1, seller, item, CollectEntry.CANCELLED, clock.getAsLong());
        homeless.put(waiting, listing);
        platform.onPlayer(seller, () -> {
            if (homeless.remove(waiting) == null) return;
            if (platform.give(seller, item) == Given.DONE) platform.save(seller);
            else homeless.put(waiting, listing);
        }, () -> { });
    }

    // ---- buying -----------------------------------------------------------------------------------------------

    /**
     * Buys a listing. The status flips to SOLD under the listing's lock. On DyMarket-IO the payment, the sale and the
     * item's move to the buyer's collection box are stored in one database transaction; when any of it is refused
     * nothing is stored and the listing is active again. Then the item is handed over on the buyer's thread.
     */
    public void buy(String id, UUID buyer, String buyerName, boolean bypassRateLimit, Consumer<Outcome> done) {
        buy(id, buyer, buyerName, bypassRateLimit, -1, done);
    }

    /**
     * Buys a listing only at the price the buyer saw ({@code expectedPrice}, minor units; below zero accepts any):
     * when staff changed the price after the buyer looked, the purchase is refused with {@code PRICE_CHANGED} and
     * nothing is charged.
     */
    public void buy(String id, UUID buyer, String buyerName, boolean bypassRateLimit, long expectedPrice, Consumer<Outcome> done) {
        Listing listing = get(id);
        if (listing == null) {
            done.accept(Outcome.of(Result.NOT_FOUND));
            return;
        }
        if (listing.seller().equals(buyer)) {
            done.accept(Outcome.of(Result.OWN_LISTING, listing));
            return;
        }
        Currency currency = currencies.get().get(listing.currency());
        if (currency == null) {
            done.accept(Outcome.of(Result.UNKNOWN_CURRENCY, listing));
            return;
        }
        if (listing.status() != ListingStatus.ACTIVE || listing.expired(clock.getAsLong())) {
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        }
        if (listing.unreadable()) {
            done.accept(Outcome.of(Result.UNREADABLE, listing));
            return;
        }
        if (!bypassRateLimit && !rateLimiter.tryAcquire(buyer, "ah-buy", settings.buyPerMinute())) {
            done.accept(Outcome.of(Result.RATE_LIMITED, listing));
            return;
        }
        if (!platform.callPurchase(listing, buyer)) {
            done.accept(Outcome.of(Result.CANCELLED, listing));
            return;
        }
        synchronized (listing) {
            if (listing.status() != ListingStatus.ACTIVE) {
                done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
                return;
            }
            if (expectedPrice >= 0 && listing.price() != expectedPrice) {
                done.accept(Outcome.of(Result.PRICE_CHANGED, listing));
                return;
            }
            listing.status(ListingStatus.SOLD);
            listing.buyer(buyer);
            listings.remove(listing.id(), listing);
        }
        platform.io(() -> settle(listing, buyer, buyerName, currency, done));
    }

    private void settle(Listing listing, UUID buyer, String buyerName, Currency currency, Consumer<Outcome> done) {
        long tax = Math.min(listing.tax(), listing.price());
        long now = clock.getAsLong();
        long[] box = {-1};
        TransactionResult paid;
        try {
            paid = bank.purchase(buyer, listing.seller(), currency, listing.price(), tax, "auction " + listing.id(), () -> {
                box[0] = storage.sell(listing.id(), buyer, listing.material(), now);
                if (box[0] < 0) throw new EconomyStore.Superseded("auction listing " + listing.id() + " is not active in storage");
            });
        } catch (EconomyStore.Superseded gone) {
            // Someone else changed it in storage; it is not for sale any more.
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not store the sale of auction listing " + listing.id() + "; nothing was charged", failure);
            reactivate(listing);
            done.accept(Outcome.of(Result.STORAGE_ERROR, listing));
            return;
        }
        if (!paid.success()) {
            reactivate(listing);
            done.accept(new Outcome(Result.PAYMENT_FAILED, listing, paid, 0, 0));
            return;
        }
        done.accept(Outcome.of(Result.OK, listing));
        Map<String, String> values = values(listing, currency);
        values.put("{net}", CurrencyFormat.format(currency, listing.price() - tax));
        values.put("{seller}", listing.sellerName());
        values.put("{player}", buyerName == null ? buyer.toString().substring(0, 8) : buyerName);
        platform.notify(listing.seller(), "auction.sold", values, true);
        if (settings.broadcastSales()) platform.broadcast("auction.sold-broadcast", values);
        handOver(new CollectEntry(box[0], buyer, listing.item(), CollectEntry.PURCHASE, now), "auction.delivered-collect", values);
    }

    /**
     * Moves an item from the collection box into the owner's inventory. It is deleted from the box after the player
     * has it. When it does not fit or the player is away it stays there and {@code noticeKey} tells them.
     */
    private void handOver(CollectEntry entry, String noticeKey, Map<String, String> values) {
        if (!handing.add(entry.id())) return;
        platform.onPlayer(entry.owner(), () -> {
            Given given = platform.give(entry.owner(), entry.item());
            if (given == Given.DONE) platform.save(entry.owner());
            platform.io(() -> {
                if (given == Given.DONE) {
                    handedOver(entry.id());
                    return;
                }
                if (given == Given.FULL && entry.reason().equals(CollectEntry.PURCHASE)) reason(entry.id(), CollectEntry.FULL_INVENTORY);
                handing.remove(entry.id());
                platform.notify(entry.owner(), given == Given.UNREADABLE ? "auction.unreadable-kept" : noticeKey, values, true);
            });
        }, () -> platform.io(() -> {
            handing.remove(entry.id());
            platform.notify(entry.owner(), noticeKey, values, true);
        }));
    }

    private void reason(long id, String reason) {
        try {
            storage.collectReason(id, reason);
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not update a collection box entry", failure);
        }
    }

    /** Deletes a box entry whose item the player has. When that fails the entry stays blocked and is deleted later. IO thread. */
    private void handedOver(long id) {
        try {
            storage.deleteCollect(id);
            delivered.remove(id);
            handing.remove(id);
        } catch (Exception failure) {
            delivered.add(id);
            logger.log(Level.WARNING, "Could not delete collection box entry " + id + " after its item was handed over (will retry)", failure);
        }
    }

    /** Finishes what storage refused earlier: deletes handed-over entries and stores items without a place. IO thread. */
    public void retry() {
        for (Long id : List.copyOf(delivered)) handedOver(id);
        for (Map.Entry<CollectEntry, Listing> entry : Map.copyOf(homeless).entrySet()) {
            CollectEntry item = entry.getKey();
            if (!homeless.remove(item, entry.getValue())) continue;
            if (toCollect(item.owner(), item.item(), item.reason(), entry.getValue()) == null) homeless.put(item, entry.getValue());
            else platform.notify(item.owner(), "auction.returned-collect", values(entry.getValue(), currencies.get().get(entry.getValue().currency())), true);
        }
    }

    /** Puts a listing back on sale in memory; in storage it never left. */
    private void reactivate(Listing listing) {
        synchronized (listing) {
            listing.status(ListingStatus.ACTIVE);
            listing.buyer(null);
            listings.put(listing.id(), listing);
        }
    }

    // ---- cancel, remove, purge, expire ----------------------------------------------------------------------

    /**
     * The seller (or an admin) takes a listing off sale; the item goes back to the seller's inventory when they are
     * online and it fits, otherwise to the seller's collection box.
     */
    public void cancel(String id, UUID actor, boolean admin, Consumer<Outcome> done) {
        Listing listing = get(id);
        if (listing == null) {
            done.accept(Outcome.of(Result.NOT_FOUND));
            return;
        }
        if (!admin && !listing.seller().equals(actor)) {
            done.accept(Outcome.of(Result.NOT_OWNER, listing));
            return;
        }
        if (!platform.callCancel(listing, actor, admin)) {
            done.accept(Outcome.of(Result.CANCELLED, listing));
            return;
        }
        if (!flip(listing, ListingStatus.CANCELLED)) {
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        }
        platform.io(() -> {
            long box, now = clock.getAsLong();
            try {
                box = storage.transitionToCollect(listing.id(), ListingStatus.CANCELLED, listing.seller(), CollectEntry.CANCELLED, now);
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not cancel auction listing " + listing.id(), failure);
                reactivate(listing);
                done.accept(Outcome.of(Result.STORAGE_ERROR, listing));
                return;
            }
            if (box < 0) {
                done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
                return;
            }
            done.accept(Outcome.of(Result.OK, listing));
            handOver(new CollectEntry(box, listing.seller(), listing.item(), CollectEntry.CANCELLED, now), "auction.returned-collect",
                    values(listing, currencies.get().get(listing.currency())));
        });
    }

    /** Admin removal: the item goes to the seller's collection box and the seller is told. */
    public void remove(String id, Consumer<Outcome> done) {
        Listing listing = get(id);
        if (listing == null) {
            done.accept(Outcome.of(Result.NOT_FOUND));
            return;
        }
        if (!flip(listing, ListingStatus.REMOVED)) {
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        }
        platform.io(() -> done.accept(Outcome.of(retire(listing, ListingStatus.REMOVED, CollectEntry.REMOVED, "auction.removed-notice")
                ? Result.OK : Result.STORAGE_ERROR, listing)));
    }

    /**
     * Staff price change of an active listing. The seller is told; the tax rate fixed at listing time applies to
     * the new price. A failed write puts the old price back.
     */
    public void changePrice(String id, long price, Consumer<Outcome> done) {
        Listing listing = get(id);
        if (listing == null) {
            done.accept(Outcome.of(Result.NOT_FOUND));
            return;
        }
        Currency currency = currencies.get().get(listing.currency());
        if (currency == null) {
            done.accept(Outcome.of(Result.UNKNOWN_CURRENCY, listing));
            return;
        }
        if (price <= 0) {
            done.accept(Outcome.of(Result.PRICE_TOO_LOW, listing));
            return;
        }
        long old;
        synchronized (listing) {
            if (listing.status() != ListingStatus.ACTIVE) {
                done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
                return;
            }
            old = listing.price();
            listing.changePrice(price);
        }
        platform.io(() -> {
            boolean stored;
            try {
                stored = storage.updatePrice(listing.id(), price);
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not change the price of auction listing " + listing.id(), failure);
                stored = false;
            }
            if (!stored) {
                synchronized (listing) {
                    if (listing.price() == price) listing.changePrice(old);
                }
                done.accept(Outcome.of(Result.STORAGE_ERROR, listing));
                return;
            }
            Map<String, String> values = values(listing, currency);
            values.put("{old}", CurrencyFormat.format(currency, old));
            platform.notify(listing.seller(), "auction.price-changed-notice", values, true);
            done.accept(Outcome.of(Result.OK, listing));
        });
    }

    /** Admin removal of every active listing of a seller; {@code count} in the outcome says how many. */
    public void purge(UUID seller, Consumer<Outcome> done) {
        List<Listing> flipped = new ArrayList<>();
        for (Listing listing : bySeller(seller)) if (flip(listing, ListingStatus.REMOVED)) flipped.add(listing);
        if (flipped.isEmpty()) {
            done.accept(Outcome.of(Result.EMPTY));
            return;
        }
        platform.io(() -> {
            int removed = 0;
            for (Listing listing : flipped)
                if (retire(listing, ListingStatus.REMOVED, CollectEntry.REMOVED, "auction.removed-notice")) removed++;
            done.accept(new Outcome(Result.OK, null, null, removed, flipped.size() - removed));
        });
    }

    /** Moves every listing past its expiry time to the seller's collection box. Runs on DyMarket-IO. */
    public int sweep() {
        retry();
        long now = clock.getAsLong();
        int expired = 0;
        for (Listing listing : active()) {
            if (!listing.expired(now) || !flip(listing, ListingStatus.EXPIRED)) continue;
            if (retire(listing, ListingStatus.EXPIRED, CollectEntry.EXPIRED, "auction.expired")) {
                expired++;
                platform.callExpire(listing);
            }
        }
        return expired;
    }

    /** ACTIVE to {@code to} under the listing's lock, and out of the active list. */
    private boolean flip(Listing listing, ListingStatus to) {
        synchronized (listing) {
            if (listing.status() != ListingStatus.ACTIVE) return false;
            listing.status(to);
            listings.remove(listing.id(), listing);
            return true;
        }
    }

    /** Stores the change and the collection-box entry together; on failure the listing is active again. IO thread. */
    private boolean retire(Listing listing, ListingStatus status, String reason, String noticeKey) {
        try {
            if (storage.transitionToCollect(listing.id(), status, listing.seller(), reason, clock.getAsLong()) < 0) {
                logger.warning("Auction listing " + listing.id() + " was no longer active in storage.");
                return false;
            }
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not move auction listing " + listing.id() + " to the collection box", failure);
            reactivate(listing);
            return false;
        }
        platform.notify(listing.seller(), noticeKey, values(listing, currencies.get().get(listing.currency())), true);
        return true;
    }

    /** Adds an item to a collection box; null when storage refused it. IO thread. */
    private CollectEntry toCollect(UUID owner, byte[] item, String reason, Listing listing) {
        long now = clock.getAsLong();
        try {
            return new CollectEntry(storage.addCollect(owner, item, reason, now), owner, item, reason, now);
        } catch (Exception failure) {
            logger.log(Level.SEVERE, "Could not put the item of auction listing " + listing.id() + " (" + label(listing) + ") into the collection box of "
                    + owner + " (will retry)", failure);
            return null;
        }
    }

    // ---- collection box ---------------------------------------------------------------------------------------

    /** Reads a collection box on DyMarket-IO and hands it to {@code done} there (null when storage failed). */
    public void collectBox(UUID owner, Consumer<List<CollectEntry>> done) {
        platform.io(() -> {
            try {
                List<CollectEntry> entries = new ArrayList<>(storage.collectBox(owner));
                entries.removeIf(entry -> handing.contains(entry.id()));
                done.accept(entries);
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not read a collection box", failure);
                done.accept(null);
            }
        });
    }

    public void collectCount(UUID owner, Consumer<Integer> done) {
        platform.io(() -> {
            try {
                done.accept(storage.collectCount(owner));
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not count a collection box", failure);
                done.accept(0);
            }
        });
    }

    /** Takes one entry of the player's box into their inventory; it stays in the box when it does not fit. */
    public void collect(UUID player, long entryId, Consumer<Outcome> done) {
        platform.io(() -> {
            CollectEntry entry;
            try {
                entry = storage.collectEntry(entryId, player);
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not read a collection box", failure);
                done.accept(Outcome.of(Result.STORAGE_ERROR));
                return;
            }
            if (entry == null || !handing.add(entryId)) {
                done.accept(Outcome.of(Result.NOT_FOUND));
                return;
            }
            take(player, List.of(entry), done);
        });
    }

    /** Takes as much of the player's box as fits; the rest stays. {@code count} given, {@code remaining} kept. */
    public void collectAll(UUID player, Consumer<Outcome> done) {
        platform.io(() -> {
            List<CollectEntry> entries;
            try {
                entries = new ArrayList<>(storage.collectBox(player));
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not read a collection box", failure);
                done.accept(Outcome.of(Result.STORAGE_ERROR));
                return;
            }
            entries.removeIf(entry -> !handing.add(entry.id()));
            if (entries.isEmpty()) {
                done.accept(Outcome.of(Result.EMPTY));
                return;
            }
            take(player, entries, done);
        });
    }

    /** Hands entries over on the player's thread; the box forgets only what the player got. */
    private void take(UUID player, List<CollectEntry> entries, Consumer<Outcome> done) {
        platform.onPlayer(player, () -> {
            List<Long> given = new ArrayList<>(), left = new ArrayList<>();
            boolean full = false;
            for (CollectEntry entry : entries) {
                Given result = platform.give(player, entry.item());
                if (result == Given.DONE) given.add(entry.id());
                else left.add(entry.id());
                full |= result == Given.FULL;
            }
            if (!given.isEmpty()) platform.save(player);
            boolean noRoom = full;
            platform.io(() -> {
                given.forEach(this::handedOver);
                left.forEach(handing::remove);
                Result result = !given.isEmpty() ? Result.OK : noRoom ? Result.INVENTORY_FULL : Result.UNREADABLE;
                done.accept(new Outcome(result, null, null, given.size(), left.size()));
            });
        }, () -> entries.forEach(entry -> handing.remove(entry.id())));
    }

    // ---- price history ----------------------------------------------------------------------------------------

    /**
     * Reads recent sales of a material in a currency on DyMarket-IO and hands the summary to {@code done} there
     * (null when storage failed). {@code days} limits how far back; at most 200 sales are looked at.
     */
    public void priceStats(String material, Currency currency, int days, Consumer<PriceStats> done) {
        long since = clock.getAsLong() - Math.max(1, days) * 86_400_000L;
        platform.io(() -> {
            try {
                done.accept(stats(storage.sales(material, currency.id(), since, 200)));
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not read the auction price history", failure);
                done.accept(null);
            }
        });
    }

    /** Lowest, average and highest price per single item over the given sales (average weighted by item count). */
    public static PriceStats stats(List<Sale> sales) {
        if (sales.isEmpty()) return PriceStats.NONE;
        long low = Long.MAX_VALUE, high = 0;
        java.math.BigInteger total = java.math.BigInteger.ZERO;
        long items = 0;
        for (Sale sale : sales) {
            int amount = Math.max(1, sale.amount());
            long each = sale.price() / amount;
            low = Math.min(low, each);
            high = Math.max(high, each);
            total = total.add(java.math.BigInteger.valueOf(sale.price()));
            items += amount;
        }
        long average = total.divide(java.math.BigInteger.valueOf(items)).longValue();
        return new PriceStats(sales.size(), (int) Math.min(Integer.MAX_VALUE, items), low, average, high);
    }

    // ---- merge ------------------------------------------------------------------------------------------------

    /** After /dymarket merge moved the stored listings: the listings in memory follow. */
    public void merged(UUID from, UUID to, String toName) {
        for (Listing listing : listings.values()) if (listing.seller().equals(from)) listing.seller(to, toName);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    /** {item}, {id}, {amount} (price), {currency}, {player} (seller), {count} (items). */
    public Map<String, String> values(Listing listing, Currency currency) {
        Map<String, String> values = new HashMap<>();
        values.put("{item}", label(listing));
        values.put("{id}", listing.id());
        values.put("{amount}", currency == null ? String.valueOf(listing.price()) : CurrencyFormat.format(currency, listing.price()));
        values.put("{currency}", currency == null ? listing.currency() : currency.plural());
        values.put("{player}", listing.sellerName());
        values.put("{count}", String.valueOf(listing.amount()));
        return values;
    }

    /** "Diamond Sword" or "Oak Log x32". */
    public static String label(Listing listing) {
        return listing.amount() > 1 ? listing.itemName() + " x" + listing.amount() : listing.itemName();
    }

    /** Continues numbering after the highest stored id (start-up). */
    public void seedIds(long last) {
        lastId.accumulateAndGet(last, Math::max);
    }

    /** The next listing number, short and easy to read, type and say. */
    private String newId() {
        return Long.toString(lastId.incrementAndGet());
    }
}
