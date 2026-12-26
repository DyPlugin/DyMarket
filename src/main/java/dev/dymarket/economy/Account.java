package dev.dymarket.economy;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A player's balances in memory, in minor units per currency. All reads and writes of the balances happen while
 * holding this object's monitor (see {@link EconomyService}); {@code dirty} marks changes not yet on disk.
 */
public final class Account {
    private final UUID id;
    private volatile String name;
    private final Map<String, Long> balances = new HashMap<>();
    /** Money on its way in: promised to this account, added once storage has accepted the payment. */
    private final Map<String, Long> reserved = new HashMap<>(2);
    /** Currencies without a stored row start at the currency's starting balance. */
    private boolean dirty;
    /** Copied by the save that is running now: not safe on disk yet although no longer dirty. */
    private boolean saving;
    private boolean evicted;
    /** The economy's list of accounts to save. */
    private final Set<Account> unsaved;
    private volatile long lastAccess = System.currentTimeMillis();

    Account(UUID id, String name, Map<String, Long> stored, Set<Account> unsaved) {
        this.id = id;
        this.name = name;
        this.unsaved = unsaved;
        if (stored != null) balances.putAll(stored);
    }

    public UUID id() { return id; }
    public String name() { return name; }
    public void name(String name) { this.name = name; }
    long lastAccess() { return lastAccess; }
    void touch() { lastAccess = System.currentTimeMillis(); }

    /** Balance of a currency; a currency without a row has its starting balance. Caller holds the monitor. */
    long get(Currency currency) {
        Long value = balances.get(currency.id());
        return value == null ? currency.startingBalance() : value;
    }

    void put(Currency currency, long value) {
        balances.put(currency.id(), value);
        dirty(true);
    }

    /** True when {@code amount} more, on top of money already promised, stays within the maximum balance. */
    boolean fits(Currency currency, long amount) {
        return get(currency) <= currency.maxBalance() - amount - reserved.getOrDefault(currency.id(), 0L);
    }

    /** Room left below the maximum balance; never negative. */
    long room(Currency currency) {
        return Math.max(0, currency.maxBalance() - get(currency) - reserved.getOrDefault(currency.id(), 0L));
    }

    /** Promises money to this account. It is saved with the payment and can be spent once {@link #arrive} was called. */
    void reserve(Currency currency, long amount) {
        balances.putIfAbsent(currency.id(), currency.startingBalance());
        reserved.merge(currency.id(), amount, Long::sum);
        dirty(true);
    }

    /** The balance including money already promised. */
    long promised(Currency currency) {
        return get(currency) + reserved.getOrDefault(currency.id(), 0L);
    }

    /** Takes a promise back: the payment failed. */
    void release(Currency currency, long amount) {
        reserved.computeIfPresent(currency.id(), (key, old) -> old <= amount ? null : old - amount);
        dirty(true);
    }

    /** Turns a promise into balance: the payment is stored, and the stored balance already holds the amount. */
    void arrive(Currency currency, long amount) {
        reserved.computeIfPresent(currency.id(), (key, old) -> old <= amount ? null : old - amount);
        balances.merge(currency.id(), amount, Long::sum);
    }

    boolean awaiting() { return !reserved.isEmpty(); }

    boolean dirty() { return dirty; }
    void dirty(boolean value) {
        dirty = value;
        if (value) unsaved.add(this);
        else unsaved.remove(this);
    }
    boolean saving() { return saving; }
    void saving(boolean value) { saving = value; }
    boolean evicted() { return evicted; }
    void evict() { evicted = true; }

    /** A copy of the balances to store, taken while holding the monitor. Promised money counts: it is saved with its payment. */
    Map<String, Long> snapshot() {
        Map<String, Long> copy = new HashMap<>(balances);
        reserved.forEach((currency, amount) -> copy.merge(currency, amount, Long::sum));
        return copy;
    }

    boolean has(String currency) {
        return balances.containsKey(currency);
    }
}
