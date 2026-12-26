package dev.dymarket.estate;

import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyFormat;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyStore;
import dev.dymarket.economy.TransactionKind;
import dev.dymarket.economy.TransactionResult;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The estate rules (selling and renting groups of DyClaim claims), free of server classes so they can be tested on
 * their own.
 *
 * <p>Threads: the player actions ({@link #list}, {@link #buy}, {@link #lease}, {@link #leave}, {@link #evict},
 * {@link #autorenew}, {@link #unlist}) are called on the acting player's thread. Storage and money run through
 * {@link Platform#io} on DyMarket-IO; every DyClaim write runs through {@link Platform#region} on the thread that
 * owns the claim's chunk. {@link #check} (renewals, grace, listing expiry) runs on DyMarket-IO. A listing's or
 * lease's state only changes while holding its monitor, and storage applies listing changes only when the stored
 * status still matches, so a listing is sold, leased or closed only once.
 */
public final class EstateService {
    public static final long HOUR = 3_600_000L;
    public static final long DAY = 24 * HOUR;

    public enum Result {
        OK, DISABLED, NOT_IN_CLAIM, NOT_OWNER, TENANT, ALREADY_LISTED, LEASED, CURRENCY_NOT_ALLOWED, UNKNOWN_CURRENCY,
        PRICE_TOO_LOW, PRICE_TOO_HIGH, DAYS_OUT_OF_RANGE, LIMIT_REACHED, CANCELLED, STORAGE_ERROR, NOT_FOUND, NOT_AVAILABLE,
        WRONG_TYPE, OWN_LISTING, PAYMENT_FAILED, CLAIM_FAILED, NO_LEASE, NOT_TENANT, ALREADY_EVICTED, REFUND_NOT_AFFORDABLE
    }

    /** Why a lease ended. */
    public enum EndReason { LEFT, EVICTED, UNPAID, UNLISTED, CLAIM_LOST, REMOVED }

    /** What happened; {@code payment} is set for {@code PAYMENT_FAILED}; {@code amount} is a refund or rent in minor units. */
    public record Outcome(Result result, EstateListing listing, Lease lease, TransactionResult payment, long amount) {
        public static Outcome of(Result result) {
            return new Outcome(result, null, null, null, 0);
        }

        public static Outcome of(Result result, EstateListing listing) {
            return new Outcome(result, listing, null, null, 0);
        }

        public static Outcome of(Result result, Lease lease) {
            return new Outcome(result, null, lease, null, 0);
        }

        public boolean ok() {
            return result == Result.OK;
        }
    }

    /** Listings and leases on disk. Every method runs on the DyMarket-IO thread. */
    public interface Storage {
        /** ACTIVE and LEASED listings. */
        List<EstateListing> loadListings() throws Exception;

        /** ACTIVE and GRACE leases. */
        List<Lease> loadLeases() throws Exception;

        void insertListing(EstateListing listing) throws Exception;

        /** One listing in any status, or null. */
        EstateListing findListing(String id) throws Exception;

        /** Remembers a sale or lease start that was paid and is not finished yet. */
        void insertDeal(Deal deal) throws Exception;

        /** Forgets a finished or undone deal; false when it was gone already. */
        boolean deleteDeal(String listingId) throws Exception;

        List<Deal> deals() throws Exception;

        /** Starts the next paid period only while the lease is open and not evicted; false otherwise. */
        boolean renewLease(String id, long paidUntil) throws Exception;

        /** Changes the stored status only when it is still {@code from}; false when it was not. */
        boolean transitionListing(String id, EstateListing.Status from, EstateListing.Status to) throws Exception;

        void insertLease(Lease lease) throws Exception;

        /** Writes the lease's paid-until time, auto-renew and eviction flags and status. */
        void updateLease(Lease lease) throws Exception;

        void endLease(String id) throws Exception;
    }

    /**
     * A paid sale or lease start whose claims are still being changed. It is stored with the payment and removed with
     * the owner's pay or the buyer's refund, so a stop or crash in between is settled by {@link #check}.
     */
    public record Deal(String listingId, EstateListing.Type type, UUID buyer, String buyerName, long price, long tax, String currency, long timestamp) { }

    /**
     * Money (the economy core). Called on DyMarket-IO. The payment and {@code work} are stored in one database
     * transaction; a refused payment does not run {@code work}, and an exception means nothing changed.
     */
    public interface Bank {
        /** Takes the full price from the payer; {@code tax} is the part that leaves the economy. */
        TransactionResult charge(UUID payer, Currency currency, long price, long tax, TransactionKind kind, String note, EconomyStore.Work work)
                throws Exception;

        /** Pays the owner of a finished deal; {@code amount} may be 0. */
        TransactionResult credit(UUID receiver, Currency currency, long amount, TransactionKind kind, String note, EconomyStore.Work work)
                throws Exception;

        /** Gives money back that this module took (a failed sale or lease). The maximum balance does not stop it. */
        TransactionResult refund(UUID receiver, Currency currency, long amount, String note, EconomyStore.Work work) throws Exception;

        /** The next rent: the tenant pays {@code price} and the owner gets it minus {@code tax}, in one step. */
        TransactionResult rent(UUID tenant, UUID owner, Currency currency, long price, long tax, String note, EconomyStore.Work work) throws Exception;

        /**
         * Moves {@code amount} (may be 0) from the owner to the tenant as a refund. With {@code partly} an owner who has
         * less pays what there is; without it the payment is refused then.
         */
        TransactionResult refundFromOwner(UUID owner, UUID tenant, Currency currency, long amount, boolean partly, String note, EconomyStore.Work work)
                throws Exception;
    }

    /** Everything that needs the server: threads, messages and API events. */
    public interface Platform {
        void io(Runnable task);

        /** Runs on the thread that owns the chunk (at once when the current thread already does). */
        void region(String world, int chunkX, int chunkZ, Runnable task);

        /** Tells a player something; with {@code keep}, an offline player is told on the next join. */
        void notify(UUID player, String key, Map<String, String> values, boolean keep);

        boolean callList(ListRequest request, List<ChunkPos> chunks);

        boolean callSale(EstateListing listing, UUID buyer);

        boolean callLeaseStart(EstateListing listing, UUID tenant);

        void callLeaseEnd(Lease lease, EndReason reason);
    }

    /** The estate settings in effect; prices are in major units of the listing currency. */
    public record Settings(String defaultCurrency, List<String> allowedCurrencies, int maxChunks, double taxPercent,
                           boolean saleEnabled, double saleMinPrice, double saleMaxPrice, boolean rentEnabled, int minDays,
                           int maxDays, Set<String> rights, long graceMillis, int refundPercent, long listingExpiryMillis) {
        public static Settings defaults() {
            return new Settings("money", List.of("money", "credits"), 64, 5.0, true, 1.0, 1_000_000_000.0, true, 1, 90,
                    Set.of("build", "containers", "doors", "trapdoors", "redstone", "entities", "teleport"), 24 * HOUR, 100, 30 * DAY);
        }
    }

    /**
     * A request to list the claim group around a chunk. {@code here} lists only that chunk. {@code limit} below zero
     * means no limit; {@code taxBasisPoints} is the owner's tax rate (0 with the bypass permission).
     */
    public record ListRequest(UUID owner, String ownerName, String world, int chunkX, int chunkZ, EstateListing.Type type,
                              String currency, long price, int days, boolean here, int limit, int taxBasisPoints) {
    }

    private final java.util.concurrent.atomic.AtomicLong lastId = new java.util.concurrent.atomic.AtomicLong();

    private final Storage storage;
    private final Bank bank;
    private final Platform platform;
    private final ClaimBridge claims;
    private final Supplier<CurrencyRegistry> currencies;
    private final LongSupplier clock;
    private final Logger logger;
    private volatile Settings settings = Settings.defaults();
    private final Map<String, EstateListing> listings = new ConcurrentHashMap<>();
    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    /** Listings whose sale or lease start is running now (the stored {@link Deal} belongs to this run). */
    private final Set<String> dealing = ConcurrentHashMap.newKeySet();
    /** Ended or changed leases storage refused to save; tried again by {@link #check}. */
    private final Set<Lease> unsaved = ConcurrentHashMap.newKeySet();
    /** Held while checking that chunks are free and reserving them for a new listing. */
    private final Object listLock = new Object();

    public EstateService(Storage storage, Bank bank, Platform platform, ClaimBridge claims, Supplier<CurrencyRegistry> currencies,
                         LongSupplier clock, Logger logger) {
        this.storage = storage;
        this.bank = bank;
        this.platform = platform;
        this.claims = claims;
        this.currencies = currencies;
        this.clock = clock;
        this.logger = logger;
    }

    public Settings settings() { return settings; }
    public void settings(Settings settings) { this.settings = settings; }
    public long now() { return clock.getAsLong(); }

    /** Replaces what is in memory (start-up). Runs on DyMarket-IO. */
    public void load(List<EstateListing> open, List<Lease> running) {
        listings.clear();
        leases.clear();
        for (EstateListing listing : open) if (listing.status().open()) listings.put(listing.id(), listing);
        for (Lease lease : running) if (lease.open()) leases.put(lease.id(), lease);
    }

    // ---- queries (memory only, any thread) ------------------------------------------------------------------

    public EstateListing get(String id) {
        return id == null ? null : listings.get(id.toLowerCase(Locale.ROOT));
    }

    /** Listings that can be bought or leased now. */
    public List<EstateListing> active() {
        long now = clock.getAsLong();
        List<EstateListing> list = new ArrayList<>();
        for (EstateListing listing : listings.values())
            if (listing.status() == EstateListing.Status.ACTIVE && !listing.expired(now)) list.add(listing);
        return list;
    }

    /** Open (active or leased) listings of an owner. */
    public List<EstateListing> byOwner(UUID owner) {
        List<EstateListing> list = new ArrayList<>();
        for (EstateListing listing : listings.values()) if (listing.status().open() && listing.owner().equals(owner)) list.add(listing);
        return list;
    }

    public int activeCount() {
        return active().size();
    }

    public EstateListing listingAt(String world, int x, int z) {
        for (EstateListing listing : listings.values()) if (listing.status().open() && listing.contains(world, x, z)) return listing;
        return null;
    }

    /** A lease by its own id or by the id of its listing. */
    public Lease lease(String id) {
        if (id == null) return null;
        String key = id.toLowerCase(Locale.ROOT);
        Lease lease = leases.get(key);
        if (lease != null) return lease;
        for (Lease open : leases.values()) if (open.listingId().equals(key)) return open;
        return null;
    }

    public Lease leaseAt(String world, int x, int z) {
        for (Lease lease : leases.values()) if (lease.open() && lease.contains(world, x, z)) return lease;
        return null;
    }

    public Lease leaseOf(EstateListing listing) {
        for (Lease lease : leases.values()) if (lease.open() && lease.listingId().equals(listing.id())) return lease;
        return null;
    }

    /** Open leases where the player is the tenant. */
    public List<Lease> leasesAsTenant(UUID player) {
        List<Lease> list = new ArrayList<>();
        for (Lease lease : leases.values()) if (lease.open() && lease.tenant().equals(player)) list.add(lease);
        return list;
    }

    /** Open leases where the player is the owner. */
    public List<Lease> leasesAsOwner(UUID player) {
        List<Lease> list = new ArrayList<>();
        for (Lease lease : leases.values()) if (lease.open() && lease.owner().equals(player)) list.add(lease);
        return list;
    }

    /** Open leases where the player is tenant or owner. */
    public List<Lease> leasesOf(UUID player) {
        List<Lease> list = new ArrayList<>();
        for (Lease lease : leases.values()) if (lease.open() && (lease.tenant().equals(player) || lease.owner().equals(player))) list.add(lease);
        return list;
    }

    // ---- connected groups -----------------------------------------------------------------------------------

    /**
     * The chunks connected to {@code start} through 4-neighbours that are all in {@code owned}, breadth first from
     * {@code start}, at most {@code cap} of them. Empty when {@code start} itself is not owned.
     */
    public static List<ChunkPos> group(Set<ChunkPos> owned, ChunkPos start, int cap) {
        List<ChunkPos> found = new ArrayList<>();
        if (!owned.contains(start) || cap <= 0) return found;
        Set<ChunkPos> seen = new HashSet<>();
        ArrayDeque<ChunkPos> queue = new ArrayDeque<>();
        queue.add(start);
        seen.add(start);
        while (!queue.isEmpty() && found.size() < cap) {
            ChunkPos chunk = queue.poll();
            found.add(chunk);
            for (ChunkPos next : List.of(new ChunkPos(chunk.x() + 1, chunk.z()), new ChunkPos(chunk.x() - 1, chunk.z()),
                    new ChunkPos(chunk.x(), chunk.z() + 1), new ChunkPos(chunk.x(), chunk.z() - 1))) {
                if (owned.contains(next) && seen.add(next)) queue.add(next);
            }
        }
        return found;
    }

    /** The owner's claim group around a chunk in one world (or only that chunk with {@code here}). */
    public List<ChunkPos> groupAt(UUID owner, String world, int x, int z, boolean here) {
        ChunkPos start = new ChunkPos(x, z);
        if (here) return List.of(start);
        Set<ChunkPos> owned = new LinkedHashSet<>();
        for (ClaimBridge.ClaimInfo info : claims.claimsOf(owner))
            if (info != null && world.equals(info.world()) && owner.equals(info.owner())) owned.add(info.chunk());
        owned.add(start);
        return group(owned, start, Math.max(1, settings.maxChunks()));
    }

    // ---- listing ----------------------------------------------------------------------------------------------

    public long minPrice(Currency currency, EstateListing.Type type) {
        return Math.max(1, currency.toMinor(type == EstateListing.Type.SALE ? settings.saleMinPrice() : 0));
    }

    public long maxPrice(Currency currency, EstateListing.Type type) {
        if (type != EstateListing.Type.SALE) return currency.maxBalance();
        return Math.min(currency.maxBalance(), currency.toMinor(settings.saleMaxPrice()));
    }

    /** Checks the parts of a request that do not need the claims. */
    Result checkTerms(ListRequest request) {
        Settings current = settings;
        boolean sale = request.type() == EstateListing.Type.SALE;
        if (sale ? !current.saleEnabled() : !current.rentEnabled()) return Result.DISABLED;
        Currency currency = currencies.get().get(request.currency());
        if (currency == null) return Result.UNKNOWN_CURRENCY;
        if (!current.allowedCurrencies().contains(currency.id())) return Result.CURRENCY_NOT_ALLOWED;
        if (request.price() < minPrice(currency, request.type())) return Result.PRICE_TOO_LOW;
        if (request.price() > maxPrice(currency, request.type())) return Result.PRICE_TOO_HIGH;
        if (!sale && (request.days() < current.minDays() || request.days() > current.maxDays())) return Result.DAYS_OUT_OF_RANGE;
        return Result.OK;
    }

    /**
     * Lists the claim group the owner stands in. The chunk must be the owner's claim; a leased or already listed
     * chunk refuses the whole group. Runs on the owner's thread; storage follows on DyMarket-IO.
     */
    public void list(ListRequest request, Consumer<Outcome> done) {
        Result terms = checkTerms(request);
        if (terms != Result.OK) {
            done.accept(Outcome.of(terms));
            return;
        }
        ClaimBridge.ClaimInfo start = claims.claimAt(request.world(), request.chunkX(), request.chunkZ());
        if (start == null) {
            done.accept(Outcome.of(Result.NOT_IN_CLAIM));
            return;
        }
        if (!request.owner().equals(start.owner())) {
            Lease lease = leaseAt(request.world(), request.chunkX(), request.chunkZ());
            done.accept(Outcome.of(lease != null && lease.tenant().equals(request.owner()) ? Result.TENANT : Result.NOT_OWNER));
            return;
        }
        List<ChunkPos> group = groupAt(request.owner(), request.world(), request.chunkX(), request.chunkZ(), request.here());
        if (!platform.callList(request, group)) {
            done.accept(Outcome.of(Result.CANCELLED));
            return;
        }
        long now = clock.getAsLong();
        long expiry = settings.listingExpiryMillis();
        EstateListing listing;
        synchronized (listLock) {
            for (ChunkPos chunk : group) {
                if (leaseAt(request.world(), chunk.x(), chunk.z()) != null) {
                    done.accept(Outcome.of(Result.LEASED));
                    return;
                }
                EstateListing taken = listingAt(request.world(), chunk.x(), chunk.z());
                if (taken != null) {
                    done.accept(Outcome.of(Result.ALREADY_LISTED, taken));
                    return;
                }
            }
            if (request.limit() >= 0 && byOwner(request.owner()).size() >= request.limit()) {
                done.accept(Outcome.of(Result.LIMIT_REACHED));
                return;
            }
            listing = new EstateListing(newId(), request.owner(), request.ownerName(), request.world(), group, request.type(),
                    request.price(), request.currency(), request.type() == EstateListing.Type.RENT ? request.days() : 0, now,
                    expiry > 0 ? now + expiry : 0, request.taxBasisPoints(), EstateListing.Status.ACTIVE);
            // Reserved at once, so a second listing of the same chunks is refused while this one is being stored.
            listings.put(listing.id(), listing);
        }
        platform.io(() -> {
            try {
                storage.insertListing(listing);
                done.accept(Outcome.of(Result.OK, listing));
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not store estate listing " + listing.id(), failure);
                synchronized (listing) {
                    listing.status(EstateListing.Status.CANCELLED);
                }
                listings.remove(listing.id(), listing);
                done.accept(Outcome.of(Result.STORAGE_ERROR, listing));
            }
        });
    }

    // ---- buying -------------------------------------------------------------------------------------------------

    /**
     * Buys a sale listing in three steps. The buyer pays, and the sale is stored with the payment as an open
     * {@link Deal}. Every claim is transferred to the buyer on its region thread. Then the owner receives the price
     * minus tax and the deal is closed. If a transfer fails, the claims already moved go back to the owner, the buyer
     * gets the full price back and the listing is cancelled.
     */
    public void buy(String id, UUID buyer, String buyerName, Consumer<Outcome> done) {
        EstateListing listing = get(id);
        Result problem = checkTake(listing, buyer, EstateListing.Type.SALE);
        if (problem != Result.OK) {
            done.accept(Outcome.of(problem, listing));
            return;
        }
        if (!platform.callSale(listing, buyer)) {
            done.accept(Outcome.of(Result.CANCELLED, listing));
            return;
        }
        if (!flip(listing, EstateListing.Status.ACTIVE, EstateListing.Status.SOLD)) {
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        }
        platform.io(() -> {
            Deal deal = open(listing, buyer, buyerName, EstateListing.Status.SOLD, done);
            if (deal == null) return;
            UUID owner = listing.owner();
            each(listing.world(), listing.chunks(), chunk -> chunk, chunk -> {
                ClaimBridge.ClaimInfo info = claims.claimAt(listing.world(), chunk.x(), chunk.z());
                return info != null && owner.equals(info.owner()) && claims.transfer(info.id(), buyer, buyerName);
            }, failed -> {
                if (failed >= 0) {
                    logger.warning("Estate sale " + listing.id() + ": the claim at chunk " + listing.chunks().get(failed) + " in "
                            + listing.world() + " could not be transferred to " + buyerName + "; undoing the sale.");
                    undoSale(listing, deal, () -> done.accept(Outcome.of(Result.CLAIM_FAILED, listing)));
                    return;
                }
                platform.io(() -> paySale(listing, deal, done));
            });
        });
    }

    /** Charges the buyer or tenant and stores the new listing status and the open deal with the payment. IO thread. */
    private Deal open(EstateListing listing, UUID buyer, String buyerName, EstateListing.Status status, Consumer<Outcome> done) {
        Currency currency = currencies.get().get(listing.currency());
        boolean sale = listing.type() == EstateListing.Type.SALE;
        Deal deal = new Deal(listing.id(), listing.type(), buyer, buyerName, listing.price(), Math.min(listing.tax(), listing.price()),
                listing.currency(), clock.getAsLong());
        dealing.add(listing.id());
        Outcome refused;
        try {
            TransactionResult charged = bank.charge(buyer, currency, deal.price(), deal.tax(),
                    sale ? TransactionKind.ESTATE_SALE : TransactionKind.ESTATE_RENT, note(deal), () -> {
                        if (!storage.transitionListing(listing.id(), EstateListing.Status.ACTIVE, status))
                            throw new EconomyStore.Superseded("estate listing " + listing.id() + " is not active in storage");
                        storage.insertDeal(deal);
                    });
            if (charged.success()) return deal;
            restore(listing, status, EstateListing.Status.ACTIVE);
            refused = new Outcome(Result.PAYMENT_FAILED, listing, null, charged, 0);
        } catch (EconomyStore.Superseded gone) {
            logger.warning(gone.getMessage());
            refused = Outcome.of(Result.NOT_AVAILABLE, listing);
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not store the deal of estate listing " + listing.id() + "; nothing was charged", failure);
            restore(listing, status, EstateListing.Status.ACTIVE);
            refused = Outcome.of(Result.STORAGE_ERROR, listing);
        }
        dealing.remove(listing.id());
        done.accept(refused);
        return null;
    }

    private static String note(Deal deal) {
        return (deal.type() == EstateListing.Type.SALE ? "estate " : "estate lease ") + deal.listingId();
    }

    /** Every claim is with the buyer: pays the owner and closes the deal. IO thread. */
    private void paySale(EstateListing listing, Deal deal, Consumer<Outcome> done) {
        Currency currency = currencies.get().get(deal.currency());
        long net = deal.price() - deal.tax();
        TransactionResult credited;
        try {
            credited = bank.credit(listing.owner(), currency, net, TransactionKind.ESTATE_SALE, note(deal), () -> close(deal));
        } catch (Exception failure) {
            // The deal stays stored: the next check pays the owner. The buyer has the claims already.
            logger.log(Level.WARNING, "Estate sale " + listing.id() + ": paying the owner could not be stored (will retry)", failure);
            dealing.remove(listing.id());
            done.accept(Outcome.of(Result.OK, listing));
            return;
        }
        if (!credited.success()) {
            logger.warning("Estate sale " + listing.id() + ": the owner could not be paid (" + credited.status() + "); undoing the sale.");
            undoSale(listing, deal, () -> done.accept(new Outcome(Result.PAYMENT_FAILED, listing, null, credited, 0)));
            return;
        }
        dealing.remove(listing.id());
        Map<String, String> values = values(listing, currency);
        values.put("{net}", CurrencyFormat.format(currency, net));
        values.put("{buyer}", name(deal.buyerName(), deal.buyer()));
        platform.notify(listing.owner(), "estate.sold-notice", values, true);
        done.accept(Outcome.of(Result.OK, listing));
    }

    private void close(Deal deal) throws Exception {
        if (!storage.deleteDeal(deal.listingId())) throw new EconomyStore.Superseded("estate deal " + deal.listingId() + " was settled already");
    }

    /** Transfers claims the buyer already has back to the owner, refunds the buyer and cancels the listing, then runs {@code after}. */
    private void undoSale(EstateListing listing, Deal deal, Runnable after) {
        each(listing.world(), listing.chunks(), chunk -> chunk, chunk -> {
            ClaimBridge.ClaimInfo info = claims.claimAt(listing.world(), chunk.x(), chunk.z());
            if (info != null && deal.buyer().equals(info.owner()) && !claims.transfer(info.id(), listing.owner(), listing.ownerName()))
                logger.severe("Estate sale " + listing.id() + ": claim " + info.id() + " at chunk " + info.chunk() + " in " + info.world()
                        + " could not be given back to " + listing.ownerName() + "; transfer it by hand.");
            return true;
        }, ignored -> platform.io(() -> refund(listing, deal, EstateListing.Status.SOLD, after)));
    }

    /** Gives the buyer or tenant the whole price back, closes the deal and cancels the listing. IO thread. */
    private void refund(EstateListing listing, Deal deal, EstateListing.Status from, Runnable after) {
        Currency currency = currencies.get().get(deal.currency());
        try {
            TransactionResult refunded = bank.refund(deal.buyer(), currency, deal.price(), note(deal) + " refund", () -> {
                close(deal);
                storage.transitionListing(listing.id(), from, EstateListing.Status.CANCELLED);
            });
            if (refunded.success()) {
                flip(listing, from, EstateListing.Status.CANCELLED);
                platform.notify(listing.owner(), "estate.listing-failed-notice", values(listing, currency), true);
            } else {
                logger.warning("Estate deal " + listing.id() + ": the refund to " + deal.buyer() + " was refused (" + refunded.status() + "; will retry).");
            }
        } catch (EconomyStore.Superseded settled) {
            logger.warning(settled.getMessage());
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Estate deal " + listing.id() + ": the refund to " + deal.buyer() + " could not be stored (will retry)", failure);
        }
        dealing.remove(listing.id());
        after.run();
    }

    /**
     * Settles deals an earlier run left open (the server stopped between the payment and its end) or storage refused
     * to finish. A sale whose claims are all with the buyer pays the owner; every other deal is undone and refunded.
     */
    private void settleOpenDeals() {
        List<Deal> open;
        try {
            open = storage.deals();
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not read open estate deals", failure);
            return;
        }
        for (Deal deal : open) {
            if (currencies.get().get(deal.currency()) == null || !dealing.add(deal.listingId())) continue;
            EstateListing stored;
            try {
                stored = listings.containsKey(deal.listingId()) ? listings.get(deal.listingId()) : storage.findListing(deal.listingId());
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not read estate listing " + deal.listingId(), failure);
                dealing.remove(deal.listingId());
                continue;
            }
            if (stored == null) {
                logger.severe("Estate deal " + deal.listingId() + " has no listing; settle it by hand.");
                continue;
            }
            EstateListing listing = stored;
            Runnable end = () -> logger.info("Estate deal " + deal.listingId() + " of " + name(deal.buyerName(), deal.buyer())
                    + " was still open and is settled now.");
            if (deal.type() == EstateListing.Type.SALE) {
                boolean all = true;
                for (ChunkPos chunk : listing.chunks()) {
                    ClaimBridge.ClaimInfo info = claims.claimAt(listing.world(), chunk.x(), chunk.z());
                    all &= info != null && deal.buyer().equals(info.owner());
                }
                if (all) paySale(listing, deal, outcome -> end.run());
                else undoSale(listing, deal, end);
            } else {
                undoLease(listing, deal, listing.chunks(), end);
            }
        }
    }

    // ---- leasing ------------------------------------------------------------------------------------------------

    /**
     * Rents a listing in three steps, like {@link #buy}: the tenant pays the first period, every claim gets timed trust
     * for the tenant (until the end of the period plus the grace time), then the lease is stored together with the
     * owner's rent minus tax. On any failure the trust is taken back, the tenant refunded and the listing cancelled.
     */
    public void lease(String id, UUID tenant, String tenantName, Consumer<Outcome> done) {
        EstateListing listing = get(id);
        Result problem = checkTake(listing, tenant, EstateListing.Type.RENT);
        if (problem != Result.OK) {
            done.accept(Outcome.of(problem, listing));
            return;
        }
        if (!platform.callLeaseStart(listing, tenant)) {
            done.accept(Outcome.of(Result.CANCELLED, listing));
            return;
        }
        if (!flip(listing, EstateListing.Status.ACTIVE, EstateListing.Status.LEASED)) {
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        }
        platform.io(() -> {
            Deal deal = open(listing, tenant, tenantName, EstateListing.Status.LEASED, done);
            if (deal == null) return;
            long now = clock.getAsLong();
            Lease lease = new Lease(newId(), listing.id(), listing.owner(), listing.ownerName(), tenant, tenantName, listing.world(),
                    listing.chunks(), listing.price(), listing.currency(), listing.days(), now, now + listing.days() * DAY, true, false,
                    listing.taxBasisPoints(), Lease.Status.ACTIVE);
            Set<String> rights = settings.rights();
            long trustUntil = lease.paidUntil() + settings.graceMillis();
            each(listing.world(), listing.chunks(), chunk -> chunk, chunk -> {
                ClaimBridge.ClaimInfo info = claims.claimAt(listing.world(), chunk.x(), chunk.z());
                return info != null && listing.owner().equals(info.owner()) && claims.setTrust(info.id(), tenant, rights, trustUntil);
            }, failed -> {
                if (failed >= 0) {
                    logger.warning("Estate lease of " + listing.id() + ": the claim at chunk " + listing.chunks().get(failed) + " in "
                            + listing.world() + " could not trust " + tenantName + "; undoing the lease.");
                    undoLease(listing, deal, listing.chunks().subList(0, failed), () -> done.accept(Outcome.of(Result.CLAIM_FAILED, listing)));
                    return;
                }
                platform.io(() -> startLease(listing, deal, lease, done));
            });
        });
    }

    /** Every claim trusts the tenant: stores the lease, pays the owner and closes the deal together. IO thread. */
    private void startLease(EstateListing listing, Deal deal, Lease lease, Consumer<Outcome> done) {
        Currency currency = currencies.get().get(deal.currency());
        long net = deal.price() - deal.tax();
        TransactionResult credited;
        try {
            credited = bank.credit(listing.owner(), currency, net, TransactionKind.ESTATE_RENT, note(deal), () -> {
                close(deal);
                storage.insertLease(lease);
            });
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not store the lease of estate listing " + listing.id() + "; undoing it", failure);
            undoLease(listing, deal, listing.chunks(), () -> done.accept(Outcome.of(Result.STORAGE_ERROR, listing)));
            return;
        }
        if (!credited.success()) {
            logger.warning("Estate lease of " + listing.id() + ": the owner could not be paid (" + credited.status() + "); undoing it.");
            undoLease(listing, deal, listing.chunks(), () -> done.accept(new Outcome(Result.PAYMENT_FAILED, listing, null, credited, 0)));
            return;
        }
        leases.put(lease.id(), lease);
        dealing.remove(listing.id());
        Map<String, String> values = values(lease, currency);
        values.put("{net}", CurrencyFormat.format(currency, net));
        platform.notify(listing.owner(), "estate.leased-notice", values, true);
        done.accept(new Outcome(Result.OK, listing, lease, null, listing.price()));
    }

    /** Takes trust back on the given chunks, refunds the tenant and cancels the listing. */
    private void undoLease(EstateListing listing, Deal deal, List<ChunkPos> trusted, Runnable after) {
        each(listing.world(), trusted, chunk -> chunk, chunk -> {
            ClaimBridge.ClaimInfo info = claims.claimAt(listing.world(), chunk.x(), chunk.z());
            if (info != null && listing.owner().equals(info.owner())) claims.removeTrust(info.id(), deal.buyer());
            return true;
        }, ignored -> platform.io(() -> refund(listing, deal, EstateListing.Status.LEASED, after)));
    }

    private Result checkTake(EstateListing listing, UUID player, EstateListing.Type type) {
        if (listing == null) return Result.NOT_FOUND;
        if (listing.type() != type) return Result.WRONG_TYPE;
        if (listing.owner().equals(player)) return Result.OWN_LISTING;
        if (currencies.get().get(listing.currency()) == null) return Result.UNKNOWN_CURRENCY;
        if (listing.status() != EstateListing.Status.ACTIVE || listing.expired(clock.getAsLong())) return Result.NOT_AVAILABLE;
        return Result.OK;
    }

    // ---- tenant and owner actions -------------------------------------------------------------------------------

    /** Turns automatic renewal on or off; {@code amount} in the outcome is 1 when it is now on. */
    public void autorenew(String leaseId, UUID tenant, Consumer<Outcome> done) {
        Lease lease = lease(leaseId);
        if (lease == null || !lease.open()) {
            done.accept(Outcome.of(Result.NO_LEASE));
            return;
        }
        if (!lease.tenant().equals(tenant)) {
            done.accept(Outcome.of(Result.NOT_TENANT, lease));
            return;
        }
        boolean on;
        synchronized (lease) {
            on = !lease.autorenew();
            lease.autorenew(on);
        }
        platform.io(() -> {
            persist(lease);
            done.accept(new Outcome(Result.OK, null, lease, null, on ? 1 : 0));
        });
    }

    /** The tenant ends the lease now, without a refund. */
    public void leave(String leaseId, UUID tenant, Consumer<Outcome> done) {
        Lease lease = lease(leaseId);
        if (lease == null || !lease.open()) {
            done.accept(Outcome.of(Result.NO_LEASE));
            return;
        }
        if (!lease.tenant().equals(tenant)) {
            done.accept(Outcome.of(Result.NOT_TENANT, lease));
            return;
        }
        if (!finish(lease, EndReason.LEFT, 0)) {
            done.accept(Outcome.of(Result.NO_LEASE, lease));
            return;
        }
        done.accept(Outcome.of(Result.OK, lease));
    }

    /**
     * The owner ends the lease when the paid period is over (no new period is charged). A lease already in grace
     * ends at once.
     */
    public void evict(String leaseId, UUID owner, Consumer<Outcome> done) {
        Lease lease = lease(leaseId);
        if (lease == null || !lease.open()) {
            done.accept(Outcome.of(Result.NO_LEASE));
            return;
        }
        if (!lease.owner().equals(owner)) {
            done.accept(Outcome.of(Result.NOT_OWNER, lease));
            return;
        }
        boolean now;
        synchronized (lease) {
            if (lease.evicted()) {
                done.accept(Outcome.of(Result.ALREADY_EVICTED, lease));
                return;
            }
            lease.evicted(true);
            now = lease.status() == Lease.Status.GRACE;
        }
        if (now) {
            finish(lease, EndReason.EVICTED, 0);
            done.accept(new Outcome(Result.OK, null, lease, null, 1));
            return;
        }
        platform.io(() -> {
            persist(lease);
            platform.notify(lease.tenant(), "estate.evict-notice", values(lease, currencies.get().get(lease.currency())), true);
            done.accept(new Outcome(Result.OK, null, lease, null, 0));
        });
    }

    /** The share of the rent a tenant gets back for the unused time of the current period. */
    public long refundFor(Lease lease, long now) {
        if (lease.status() != Lease.Status.ACTIVE) return 0;
        long period = lease.periodMillis();
        long left = Math.min(period, lease.paidUntil() - now);
        if (period <= 0 || left <= 0) return 0;
        return BigInteger.valueOf(lease.price()).multiply(BigInteger.valueOf(left)).multiply(BigInteger.valueOf(settings.refundPercent()))
                .divide(BigInteger.valueOf(period).multiply(BigInteger.valueOf(100))).longValue();
    }

    /**
     * Takes a listing off the market. The owner (or an admin with {@code admin}) may do this; a leased listing ends
     * its lease at once and the tenant gets {@code refund-on-owner-cancel-percent} of the unused time back from the
     * owner. An owner who cannot pay that refund is refused; an admin removal pays what the owner has.
     * {@code amount} in the outcome is the refund.
     */
    public void unlist(String id, UUID actor, boolean admin, Consumer<Outcome> done) {
        EstateListing listing = get(id);
        if (listing == null || !listing.status().open()) {
            done.accept(Outcome.of(Result.NOT_FOUND));
            return;
        }
        if (!admin && !listing.owner().equals(actor)) {
            done.accept(Outcome.of(Result.NOT_OWNER, listing));
            return;
        }
        EstateListing.Status target = admin && !listing.owner().equals(actor) ? EstateListing.Status.REMOVED : EstateListing.Status.CANCELLED;
        EndReason reason = target == EstateListing.Status.REMOVED ? EndReason.REMOVED : EndReason.UNLISTED;
        if (dealing.contains(listing.id())) {
            // Somebody is buying or renting it at this moment.
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return;
        }
        Lease lease = leaseOf(listing);
        Currency currency = currencies.get().get(listing.currency());
        if (lease == null) {
            EstateListing.Status from = listing.status();
            if (!flip(listing, from, target)) {
                done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
                return;
            }
            platform.io(() -> {
                if (!storeFlip(listing, from, target, done)) return;
                if (target == EstateListing.Status.REMOVED) platform.notify(listing.owner(), "estate.removed-notice", values(listing, currency), true);
                done.accept(Outcome.of(Result.OK, listing));
            });
            return;
        }
        long refund = currency == null ? 0 : refundFor(lease, clock.getAsLong());
        platform.io(() -> {
            if (!flip(listing, EstateListing.Status.LEASED, target)) {
                done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
                return;
            }
            long paid;
            try {
                paid = endWithRefund(lease, reason, refund, currency, admin, () -> {
                    if (!storage.transitionListing(listing.id(), EstateListing.Status.LEASED, target))
                        throw new EconomyStore.Superseded("estate listing " + listing.id() + " is not leased in storage");
                });
            } catch (EconomyStore.Superseded gone) {
                logger.warning(gone.getMessage());
                done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
                return;
            } catch (Exception failure) {
                logger.log(Level.WARNING, "Could not end the lease of estate listing " + listing.id() + "; nothing was refunded", failure);
                restore(listing, target, EstateListing.Status.LEASED);
                done.accept(Outcome.of(Result.STORAGE_ERROR, listing));
                return;
            }
            if (paid < 0) {
                restore(listing, target, EstateListing.Status.LEASED);
                done.accept(new Outcome(Result.REFUND_NOT_AFFORDABLE, listing, lease, null, refund));
                return;
            }
            if (target == EstateListing.Status.REMOVED) platform.notify(listing.owner(), "estate.removed-notice", values(listing, currency), true);
            done.accept(new Outcome(Result.OK, listing, lease, null, paid));
        });
    }

    /**
     * Ends a lease and pays the refund from the owner, both stored together with {@code work}. With {@code partly} an
     * owner who has less pays what there is. Returns what was paid, or -1 when the owner could not pay all of it
     * without {@code partly}; then nothing changed. IO thread.
     */
    private long endWithRefund(Lease lease, EndReason reason, long refund, Currency currency, boolean partly, EconomyStore.Work work) throws Exception {
        long amount = currency == null ? 0 : refund;
        TransactionResult moved = bank.refundFromOwner(lease.owner(), lease.tenant(), currency, amount, partly,
                "estate lease " + lease.id() + " refund", () -> {
                    storage.endLease(lease.id());
                    work.run();
                });
        if (!moved.success()) {
            if (!partly) return -1;
            throw new IllegalStateException("the refund was refused (" + moved.status() + ")");
        }
        long paid = moved.transaction() == null ? 0 : moved.transaction().amount();
        if (paid < amount)
            logger.warning("Estate lease " + lease.id() + ": the owner could only refund " + CurrencyFormat.format(currency, paid)
                    + " of " + CurrencyFormat.format(currency, amount) + " to " + lease.tenantName() + ".");
        finish(lease, reason, paid);
        return paid;
    }

    /** Ends a lease whose claim is gone. When the refund cannot be stored the lease still ends, and the log names the refund. IO thread. */
    private void endLost(Lease lease, long refund, Currency currency, EconomyStore.Work work) {
        if (!lease.open()) return;
        try {
            endWithRefund(lease, EndReason.CLAIM_LOST, refund, currency, true, work);
        } catch (Exception failure) {
            logger.log(Level.SEVERE, "Estate lease " + lease.id() + " ended because its claim is gone, but the refund of "
                    + (currency == null ? String.valueOf(refund) : CurrencyFormat.format(currency, refund)) + " to " + lease.tenantName()
                    + " could not be stored; refund it by hand", failure);
            finish(lease, EndReason.CLAIM_LOST, 0);
        }
    }

    // ---- claims changed by DyClaim ------------------------------------------------------------------------------

    /**
     * A claim left {@code previousOwner} (removed, or transferred outside DyMarket): every open listing and lease of
     * that owner containing the chunk ends; tenants get the unused time back at the refund percentage. Any thread.
     */
    public void claimLost(String world, int x, int z, UUID previousOwner) {
        List<EstateListing> affected = new ArrayList<>();
        for (EstateListing listing : listings.values())
            if (listing.status().open() && listing.owner().equals(previousOwner) && listing.contains(world, x, z)) affected.add(listing);
        Set<String> handled = new HashSet<>();
        for (EstateListing listing : affected) {
            Lease lease = leaseOf(listing);
            EstateListing.Status from = listing.status();
            if (!flip(listing, from, EstateListing.Status.CANCELLED)) continue;
            if (lease != null) handled.add(lease.id());
            Currency currency = currencies.get().get(listing.currency());
            long refund = lease == null || currency == null ? 0 : refundFor(lease, clock.getAsLong());
            platform.io(() -> {
                close(listing, from, EstateListing.Status.CANCELLED);
                platform.notify(listing.owner(), "estate.listing-ended-claim", values(listing, currency), true);
                if (lease != null) endLost(lease, refund, currency, () -> { });
            });
        }
        for (Lease lease : leases.values()) {
            if (!lease.open() || handled.contains(lease.id()) || !lease.owner().equals(previousOwner) || !lease.contains(world, x, z)) continue;
            Currency currency = currencies.get().get(lease.currency());
            long refund = currency == null ? 0 : refundFor(lease, clock.getAsLong());
            platform.io(() -> endLost(lease, refund, currency, () -> { }));
        }
    }

    // ---- renewals, grace and expiry -----------------------------------------------------------------------------

    /**
     * Expires old listings and moves leases along: a paid period that is over is renewed when auto-renew is on and
     * the tenant can pay, otherwise the lease enters grace; after the grace time (or at once for an evicted lease)
     * the trust is taken back and the lease ends. Runs on DyMarket-IO.
     */
    public void check() {
        for (Lease lease : List.copyOf(unsaved)) persist(lease);
        settleOpenDeals();
        long now = clock.getAsLong();
        for (EstateListing listing : new ArrayList<>(listings.values())) {
            if (listing.status() != EstateListing.Status.ACTIVE || !listing.expired(now)) continue;
            if (!flip(listing, EstateListing.Status.ACTIVE, EstateListing.Status.EXPIRED)) continue;
            close(listing, EstateListing.Status.ACTIVE, EstateListing.Status.EXPIRED);
            platform.notify(listing.owner(), "estate.listing-expired", values(listing, currencies.get().get(listing.currency())), true);
        }
        for (Lease lease : new ArrayList<>(leases.values())) {
            try {
                advance(lease, now);
            } catch (RuntimeException failure) {
                logger.log(Level.WARNING, "Estate lease " + lease.id() + " could not be checked", failure);
            }
        }
    }

    private void advance(Lease lease, long now) {
        if (!lease.open() || now < lease.paidUntil()) return;
        if (lease.evicted()) {
            finish(lease, EndReason.EVICTED, 0);
            return;
        }
        if (lease.autorenew() && renew(lease)) return;
        if (now >= lease.paidUntil() + settings.graceMillis()) {
            finish(lease, EndReason.UNPAID, 0);
            return;
        }
        boolean entered;
        synchronized (lease) {
            entered = lease.status() == Lease.Status.ACTIVE;
            if (entered) lease.status(Lease.Status.GRACE);
        }
        if (!entered) return;
        persist(lease);
        Currency currency = currencies.get().get(lease.currency());
        Map<String, String> values = values(lease, currency);
        long left = Math.max(0, lease.paidUntil() + settings.graceMillis() - now);
        values.put("{hours}", String.valueOf((left + HOUR - 1) / HOUR));
        platform.notify(lease.tenant(), lease.autorenew() ? "estate.grace-unpaid" : "estate.grace", values, true);
        platform.notify(lease.owner(), "estate.grace-owner", values, true);
    }

    /** Charges the next period; on success extends the lease and the trust. IO thread. */
    private boolean renew(Lease lease) {
        Currency currency = currencies.get().get(lease.currency());
        if (currency == null) return false;
        String note = "estate lease " + lease.id() + " renewal";
        long tax = Math.min(lease.tax(), lease.price());
        long net = lease.price() - tax;
        long before = lease.paidUntil();
        long until = nextPaidUntil(before, lease.periodMillis(), clock.getAsLong());
        try {
            TransactionResult paid = bank.rent(lease.tenant(), lease.owner(), currency, lease.price(), tax, note, () -> {
                if (!lease.open() || lease.evicted() || !storage.renewLease(lease.id(), until))
                    throw new EconomyStore.Superseded("estate lease " + lease.id() + " ended before its renewal");
            });
            if (!paid.success()) return false;
        } catch (EconomyStore.Superseded ended) {
            return false;
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Estate lease " + lease.id() + ": the renewal could not be stored; nothing was charged (will retry)", failure);
            return false;
        }
        boolean over, evictedMeanwhile;
        synchronized (lease) {
            evictedMeanwhile = lease.open() && lease.evicted();
            over = !lease.open() || evictedMeanwhile;
            if (!over) {
                lease.paidUntil(until);
                lease.status(Lease.Status.ACTIVE);
            }
        }
        if (over) {
            // Ended or evicted while the payment was being stored (the tenant left, or the owner chose to end it at
            // that moment): the owner's share and the tax go back, and no new period starts.
            try {
                bank.refundFromOwner(lease.owner(), lease.tenant(), currency, net, true, note + " refund", () -> { });
                if (tax > 0) bank.refund(lease.tenant(), currency, tax, note + " refund", () -> { });
            } catch (Exception failure) {
                logger.log(Level.SEVERE, "Estate lease " + lease.id() + " ended during its renewal, and the refund of "
                        + CurrencyFormat.format(currency, lease.price()) + " to " + lease.tenantName() + " could not be stored; refund it by hand", failure);
            }
            if (evictedMeanwhile) finish(lease, EndReason.EVICTED, 0);
            return true;
        }
        long trustUntil = until + settings.graceMillis();
        Set<String> rights = settings.rights();
        UUID tenant = lease.tenant();
        UUID owner = lease.owner();
        each(lease.world(), lease.chunks(), chunk -> chunk, chunk -> {
            ClaimBridge.ClaimInfo info = claims.claimAt(lease.world(), chunk.x(), chunk.z());
            if (info == null || !owner.equals(info.owner()) || !claims.setTrust(info.id(), tenant, rights, trustUntil))
                logger.warning("Estate lease " + lease.id() + ": could not extend the trust on chunk " + chunk + " in " + lease.world() + ".");
            return true;
        }, ignored -> { });
        Map<String, String> values = values(lease, currency);
        values.put("{net}", CurrencyFormat.format(currency, net));
        platform.notify(tenant, "estate.renewed", values, true);
        platform.notify(owner, "estate.rent-received", values, true);
        return true;
    }

    /**
     * The end of the next paid period. It continues from the old end, so a tenant who paid late in grace pays for
     * the time they used; but when that end would already be past (the server was off for longer than a period),
     * the new period starts now, so the tenant is never charged again and again for days nobody could use.
     */
    static long nextPaidUntil(long paidUntil, long period, long now) {
        long until = paidUntil + period;
        return until > now ? until : now + period;
    }

    /**
     * Ends a lease once: status ENDED, the listing closes, trust is taken back on every claim of the group and
     * both parties are told. {@code refund} is what the tenant got back (for the message). Any thread.
     */
    boolean finish(Lease lease, EndReason reason, long refund) {
        synchronized (lease) {
            if (!lease.open()) return false;
            lease.status(Lease.Status.ENDED);
        }
        leases.remove(lease.id(), lease);
        EstateListing listing = listings.get(lease.listingId());
        boolean closeListing = listing != null && flip(listing, EstateListing.Status.LEASED, EstateListing.Status.ENDED);
        Currency currency = currencies.get().get(lease.currency());
        Map<String, String> values = values(lease, currency);
        values.put("{refund}", currency == null ? String.valueOf(refund) : CurrencyFormat.format(currency, refund));
        platform.io(() -> {
            persist(lease);
            if (closeListing) close(listing, EstateListing.Status.LEASED, EstateListing.Status.ENDED);
        });
        UUID tenant = lease.tenant();
        each(lease.world(), lease.chunks(), chunk -> chunk, chunk -> {
            ClaimBridge.ClaimInfo info = claims.claimAt(lease.world(), chunk.x(), chunk.z());
            if (info != null) claims.removeTrust(info.id(), tenant);
            return true;
        }, ignored -> { });
        switch (reason) {
            case LEFT -> platform.notify(lease.owner(), "estate.lease-left", values, true);
            case EVICTED -> {
                platform.notify(tenant, "estate.lease-ended-evicted", values, true);
                platform.notify(lease.owner(), "estate.lease-ended-owner", values, true);
            }
            case UNPAID -> {
                platform.notify(tenant, "estate.lease-ended-unpaid", values, true);
                platform.notify(lease.owner(), "estate.lease-ended-owner", values, true);
            }
            case UNLISTED -> platform.notify(tenant, "estate.lease-ended-unlisted", values, true);
            case CLAIM_LOST -> platform.notify(tenant, "estate.lease-ended-claim", values, true);
            case REMOVED -> platform.notify(tenant, "estate.lease-ended-removed", values, true);
        }
        platform.callLeaseEnd(lease, reason);
        return true;
    }

    // ---- state helpers ------------------------------------------------------------------------------------------

    /** {@code from} to {@code to} under the listing's lock; a listing that is no longer open leaves memory. */
    private boolean flip(EstateListing listing, EstateListing.Status from, EstateListing.Status to) {
        synchronized (listing) {
            if (listing.status() != from) return false;
            listing.status(to);
            if (!to.open()) listings.remove(listing.id(), listing);
            return true;
        }
    }

    /** Stores a flip already made in memory; on failure puts the listing back and reports. IO thread. */
    private boolean storeFlip(EstateListing listing, EstateListing.Status from, EstateListing.Status to, Consumer<Outcome> done) {
        try {
            if (storage.transitionListing(listing.id(), from, to)) return true;
            logger.warning("Estate listing " + listing.id() + " was no longer " + from + " in storage.");
            done.accept(Outcome.of(Result.NOT_AVAILABLE, listing));
            return false;
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not change estate listing " + listing.id() + " to " + to, failure);
            restore(listing, to, from);
            done.accept(Outcome.of(Result.STORAGE_ERROR, listing));
            return false;
        }
    }

    private void restore(EstateListing listing, EstateListing.Status from, EstateListing.Status to) {
        synchronized (listing) {
            if (listing.status() != from) return;
            listing.status(to);
            if (to.open()) listings.put(listing.id(), listing);
        }
    }

    /** Moves a listing to a closed status in memory (if still {@code from}) and in storage. IO thread. */
    private void close(EstateListing listing, EstateListing.Status from, EstateListing.Status to) {
        flip(listing, from, to);
        try {
            storage.transitionListing(listing.id(), from, to);
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not close estate listing " + listing.id(), failure);
        }
    }

    private void persist(Lease lease) {
        try {
            storage.updateLease(lease);
            unsaved.remove(lease);
        } catch (Exception failure) {
            unsaved.add(lease);
            logger.log(Level.WARNING, "Could not save estate lease " + lease.id() + " (will retry)", failure);
        }
    }

    /**
     * Runs {@code step} for each item on the thread owning its chunk, one after another. {@code done} gets the index
     * of the first item whose step returned false (or threw), or -1 when all succeeded.
     */
    private <T> void each(String world, List<T> items, Function<T, ChunkPos> where, Predicate<T> step, IntConsumer done) {
        next(world, List.copyOf(items), 0, where, step, done);
    }

    private <T> void next(String world, List<T> items, int index, Function<T, ChunkPos> where, Predicate<T> step, IntConsumer done) {
        if (index >= items.size()) {
            done.accept(-1);
            return;
        }
        T item = items.get(index);
        ChunkPos chunk = where.apply(item);
        platform.region(world, chunk.x(), chunk.z(), () -> {
            boolean ok;
            try {
                ok = step.test(item);
            } catch (RuntimeException failure) {
                logger.log(Level.WARNING, "DyClaim refused a change at chunk " + chunk + " in " + world, failure);
                ok = false;
            }
            if (ok) next(world, items, index + 1, where, step, done);
            else done.accept(index);
        });
    }

    // ---- merge ------------------------------------------------------------------------------------------------

    /** After /dymarket merge moved the stored rows: listings and leases in memory follow. */
    public void merged(UUID from, UUID to, String toName) {
        for (EstateListing listing : listings.values()) if (listing.owner().equals(from)) listing.owner(to, toName);
        for (Lease lease : leases.values()) {
            if (lease.owner().equals(from)) lease.owner(to, toName);
            if (lease.tenant().equals(from)) lease.tenant(to, toName);
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    /** {@code amount * numerator / denominator}, rounded down, without overflow. */
    public static long share(long amount, long numerator, long denominator) {
        if (denominator == 0) return 0;
        return BigInteger.valueOf(amount).multiply(BigInteger.valueOf(numerator)).divide(BigInteger.valueOf(denominator)).longValue();
    }

    /** {id}, {world}, {chunks}, {amount} (price), {currency}, {player} (owner), {days}. */
    public Map<String, String> values(EstateListing listing, Currency currency) {
        Map<String, String> values = new HashMap<>();
        values.put("{id}", listing.id());
        values.put("{world}", listing.world());
        values.put("{chunks}", String.valueOf(listing.chunks().size()));
        values.put("{amount}", currency == null ? String.valueOf(listing.price()) : CurrencyFormat.format(currency, listing.price()));
        values.put("{currency}", currency == null ? listing.currency() : currency.plural());
        values.put("{player}", listing.ownerName());
        values.put("{days}", String.valueOf(listing.days()));
        return values;
    }

    /** {id} (listing), {lease}, {world}, {chunks}, {amount} (rent), {currency}, {player} (owner), {tenant}, {days}. */
    public Map<String, String> values(Lease lease, Currency currency) {
        Map<String, String> values = new HashMap<>();
        values.put("{id}", lease.listingId());
        values.put("{lease}", lease.id());
        values.put("{world}", lease.world());
        values.put("{chunks}", String.valueOf(lease.chunks().size()));
        values.put("{amount}", currency == null ? String.valueOf(lease.price()) : CurrencyFormat.format(currency, lease.price()));
        values.put("{currency}", currency == null ? lease.currency() : currency.plural());
        values.put("{player}", lease.ownerName());
        values.put("{tenant}", lease.tenantName());
        values.put("{days}", String.valueOf(lease.days()));
        return values;
    }

    private static String name(String name, UUID id) {
        return name == null ? id.toString().substring(0, 8) : name;
    }

    /** Continues numbering after the highest stored id (start-up). */
    public void seedIds(long last) {
        lastId.accumulateAndGet(last, Math::max);
    }

    /** The next listing number, short and easy to read, type and say. */
    private String newId() {
        return Long.toString(lastId.incrementAndGet());
    }

    /** Open listings and leases, for tests and the API. */
    Collection<Lease> allLeases() {
        return leases.values();
    }
}
