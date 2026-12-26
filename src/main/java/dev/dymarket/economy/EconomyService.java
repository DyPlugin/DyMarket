package dev.dymarket.economy;

import dev.dymarket.economy.TransactionResult.Status;
import dev.dymarket.storage.IoThread;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Balances in memory, written behind to storage. Thread-safe: each account is changed only while holding its
 * monitor, and a change that touches several accounts takes the monitors in UUID order, so no two operations can
 * interleave on one account and no lock order can deadlock. No operation leaves a balance below zero or above the
 * currency's maximum; such operations fail without changing anything. Every change is logged as a {@link Transaction}.
 *
 * <p>Two rules keep the file on disk correct at any moment, also after a crash:
 * <ul>
 * <li>Changes hold the read side of {@code cut}; a save takes its copies under the write side. A save therefore holds
 * a payment completely (both balances, the log line, the reversal mark) or not at all.</li>
 * <li>A payment that belongs to something else in storage (a sold listing, a lease) goes through {@link #settle}: the
 * payment and the storage change are one database transaction.</li>
 * </ul>
 * All saving happens on DyMarket-IO.
 */
public class EconomyService {
    /** Asked before every change (for {@code BalanceChangeEvent}); false cancels it. Delta is signed. */
    public interface ChangeGuard {
        boolean allow(UUID player, Currency currency, long delta, TransactionKind kind);
    }

    /**
     * One line of a joined payment (see {@link #settle}). A null side means money entering or leaving the economy.
     *
     * @param giveBack the receiver gets their own money back: the maximum balance and a cancelled change event do not stop it
     * @param upTo     moves what the payer has and the receiver can hold; a line with nothing to move is skipped
     */
    public record Move(UUID from, UUID to, Currency currency, long amount, TransactionKind kind, String note, boolean giveBack, boolean upTo) {
        /** Stands for the payer's whole balance (account merges). */
        private static final long ALL = -1;

        public static Move take(UUID from, Currency currency, long amount, TransactionKind kind, String note) {
            return new Move(from, null, currency, amount, kind, note, false, false);
        }

        public static Move give(UUID to, Currency currency, long amount, TransactionKind kind, String note) {
            return new Move(null, to, currency, amount, kind, note, false, false);
        }

        public static Move giveBack(UUID to, Currency currency, long amount, TransactionKind kind, String note) {
            return new Move(null, to, currency, amount, kind, note, true, false);
        }

        public static Move upTo(UUID from, UUID to, Currency currency, long amount, TransactionKind kind, String note) {
            return new Move(from, to, currency, amount, kind, note, false, true);
        }
    }

    /** What a joined payment changed in memory, to finish or undo it. */
    private record Step(Account from, Account to, Currency currency, long amount) { }

    private final EconomyStore store;
    private final IoThread io;
    private final Logger logger;
    private volatile CurrencyRegistry currencies;
    private final Map<UUID, Account> accounts = new ConcurrentHashMap<>();
    /** Accounts with changes that are not on disk yet; a save looks at these only. */
    private final Set<Account> dirty = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Transaction> pending = new ConcurrentLinkedQueue<>();
    /** Logged but not yet written transactions, by id, so rollback and the log see them at once. */
    private final Map<String, Transaction> unsaved = new ConcurrentHashMap<>();
    /** Original transaction id to the id of the transaction that reversed it, not yet written. */
    private final Map<String, String> reversals = new ConcurrentHashMap<>();
    private final Map<String, ExternalEconomy> externals = new ConcurrentHashMap<>();
    private final Object rollbackLock = new Object();
    private final ReentrantReadWriteLock cut = new ReentrantReadWriteLock();
    /** Set under the write side of {@code cut} before the last save: later changes would be lost, so they are refused. */
    private boolean closed;
    private volatile ChangeGuard guard = (player, currency, delta, kind) -> true;
    private volatile Consumer<Transaction> listener = transaction -> { };

    public EconomyService(EconomyStore store, IoThread io, CurrencyRegistry currencies, Logger logger) {
        this.store = store;
        this.io = io;
        this.currencies = currencies;
        this.logger = logger;
    }

    public CurrencyRegistry currencies() { return currencies; }
    public void currencies(CurrencyRegistry registry) { this.currencies = registry; }
    public void guard(ChangeGuard guard) { this.guard = guard == null ? (p, c, d, k) -> true : guard; }
    /** Called after every logged transaction, outside the account locks (staff alerts). */
    public void listener(Consumer<Transaction> listener) { this.listener = listener == null ? t -> { } : listener; }

    public void external(String currency, ExternalEconomy economy) {
        if (economy == null) externals.remove(currency);
        else externals.put(currency, economy);
    }

    // ---- accounts -------------------------------------------------------------------------------------------

    /** The account, loaded from storage on first use (waiting for the IO thread when called elsewhere). */
    public Account account(UUID id) {
        Account account = accounts.get(id);
        if (account != null) {
            account.touch();
            return account;
        }
        try {
            // Added on the IO thread, where accounts are also dropped, so an old copy can never replace a newer one.
            return io.call(() -> {
                Account existing = accounts.get(id);
                if (existing != null) return existing;
                EconomyStore.StoredAccount stored = store.loadAccount(id);
                Account created = new Account(id, stored == null ? null : stored.name(), stored == null ? null : stored.balances(), dirty);
                existing = accounts.putIfAbsent(id, created);
                return existing != null ? existing : created;
            });
        } catch (Exception failure) {
            throw new IllegalStateException("Could not load the account of " + id + ": " + failure.getMessage(), failure);
        }
    }

    /** The account when it is already in memory, else null. Never touches storage. */
    public Account cached(UUID id) {
        return accounts.get(id);
    }

    public boolean loaded(UUID id) {
        return accounts.containsKey(id);
    }

    /** Loads an account and gives it a row for each currency (the starting balance) and the current name. */
    public void ensure(UUID id, String name) {
        while (true) {
            Account account = account(id);
            TransactionResult result = locked(List.of(account), () -> {
                if (name != null && !name.equals(account.name())) {
                    account.name(name);
                    account.dirty(true);
                }
                for (Currency currency : currencies.all())
                    if (!currency.external() && !account.has(currency.id())) account.put(currency, currency.startingBalance());
                return TransactionResult.success(0, List.of());
            });
            if (result != null) return;
        }
    }

    public long balance(UUID id, Currency currency) {
        if (currency.external()) {
            ExternalEconomy external = externals.get(currency.id());
            return external != null && external.available() ? external.balance(id) : 0;
        }
        Account account = account(id);
        synchronized (account) {
            return account.get(currency);
        }
    }

    /** Balance from memory only; -1 when the account is not loaded. */
    public long cachedBalance(UUID id, Currency currency) {
        if (currency.external()) return balance(id, currency);
        Account account = accounts.get(id);
        if (account == null) return -1;
        synchronized (account) {
            return account.get(currency);
        }
    }

    // ---- operations -----------------------------------------------------------------------------------------

    public TransactionResult deposit(UUID to, Currency currency, long amount, TransactionKind kind, String note) {
        return move(null, to, currency, amount, kind, note, null, false);
    }

    public TransactionResult withdraw(UUID from, Currency currency, long amount, TransactionKind kind, String note) {
        return move(from, null, currency, amount, kind, note, null, false);
    }

    /** Player-to-player transfers of a currency that is not transferable are refused for {@code PAY}. */
    public TransactionResult transfer(UUID from, UUID to, Currency currency, long amount, TransactionKind kind, String note) {
        if (currency == null) return TransactionResult.of(Status.UNKNOWN_CURRENCY);
        if (kind == TransactionKind.PAY && !currency.transferable()) return TransactionResult.of(Status.NOT_TRANSFERABLE);
        return move(from, to, currency, amount, kind, note, null, false);
    }

    /**
     * A deposit with an external id (a web store order). The same id is applied once: a second call returns
     * {@code ALREADY_APPLIED} and changes nothing. A success is already on disk; when it could not be written nothing
     * changes and the result is {@code UNAVAILABLE}, so the store can send the order again. Waits for storage, so call
     * it off the server threads.
     */
    public TransactionResult give(UUID to, Currency currency, long amount, TransactionKind kind, String note, String externalId) {
        if (externalId == null || externalId.isBlank()) return move(null, to, currency, amount, kind, note, null, false);
        return deliver(List.of(Move.give(to, currency, amount, kind, note)), externalId);
    }

    /** Like {@link #give} for several lines that belong to one external id: all of them arrive or none. */
    public TransactionResult deliver(List<Move> moves, String externalId) {
        try {
            return io.call(() -> store.externalIdExists(externalId) ? TransactionResult.of(Status.ALREADY_APPLIED)
                    : settleNow(moves, externalId, null));
        } catch (Exception failure) {
            logger.warning("Could not deliver transaction id " + externalId + ": " + failure.getMessage());
            return TransactionResult.of(Status.UNAVAILABLE);
        }
    }

    /** Sets a balance exactly, logged as {@code SET} with the difference. */
    public TransactionResult set(UUID id, Currency currency, long amount, String note) {
        if (currency == null) return TransactionResult.of(Status.UNKNOWN_CURRENCY);
        if (amount < 0 || amount > currency.maxBalance()) return TransactionResult.of(amount < 0 ? Status.INVALID_AMOUNT : Status.MAX_BALANCE);
        if (currency.external()) {
            long delta = amount - balance(id, currency);
            if (delta == 0) return TransactionResult.success(amount, List.of());
            TransactionResult result = delta > 0 ? move(null, id, currency, delta, TransactionKind.SET, note, null, false)
                    : move(id, null, currency, -delta, TransactionKind.SET, note, null, false);
            return result.success() ? TransactionResult.success(amount, result.transactions()) : result;
        }
        Account current = loadOrNull(id);
        if (current == null) return TransactionResult.of(Status.UNAVAILABLE);
        long before;
        synchronized (current) {
            before = current.get(currency);
        }
        if (before != amount && !guard.allow(id, currency, amount - before, TransactionKind.SET)) return TransactionResult.of(Status.CANCELLED);
        return change(id, account -> {
            long old = account.get(currency);
            if (old == amount) return TransactionResult.success(amount, List.of());
            if (amount > old && !account.fits(currency, amount - old)) return TransactionResult.of(Status.MAX_BALANCE, old);
            account.put(currency, amount);
            return TransactionResult.success(amount, List.of(record(difference(id, currency, old, amount, TransactionKind.SET, note))));
        });
    }

    /**
     * Sets an imported balance, logged as {@code IMPORT}, only when the player's balance is still zero or the
     * untouched starting balance. Returns false when the player already has money of their own in DyMarket.
     */
    public boolean importBalance(UUID id, String name, Currency currency, long amount) {
        if (currency == null || currency.external() || amount < 0) return false;
        return change(id, account -> {
            long old = account.get(currency);
            if (old != 0 && old != currency.startingBalance()) return TransactionResult.of(Status.ALREADY_APPLIED);
            long value = Math.min(amount, currency.maxBalance());
            if (name != null && account.name() == null) account.name(name);
            account.put(currency, value);
            if (old == value) return TransactionResult.success(value, List.of());
            return TransactionResult.success(value, List.of(record(difference(id, currency, old, value, TransactionKind.IMPORT, "import"))));
        }).success();
    }

    private static Transaction difference(UUID id, Currency currency, long old, long value, TransactionKind kind, String note) {
        boolean up = value > old;
        return new Transaction(Transaction.newId(), System.currentTimeMillis(), kind, currency.id(), up ? null : id, up ? id : null,
                Math.abs(value - old), up ? 0 : value, up ? value : 0, note, null, null);
    }

    /**
     * Turns one currency into another on the same account in one step (credits to money). Both changes are
     * checked before either happens and are logged as two {@code EXCHANGE} transactions.
     */
    public TransactionResult convert(UUID id, Currency from, long fromAmount, Currency to, long toAmount, String note) {
        if (from == null || to == null) return TransactionResult.of(Status.UNKNOWN_CURRENCY);
        if (fromAmount <= 0 || toAmount <= 0 || from.id().equals(to.id())) return TransactionResult.of(Status.INVALID_AMOUNT);
        if (from.external() || to.external()) {
            TransactionResult taken = move(id, null, from, fromAmount, TransactionKind.EXCHANGE, note, null, false);
            if (!taken.success()) return taken;
            TransactionResult added = move(null, id, to, toAmount, TransactionKind.EXCHANGE, note, null, false);
            if (added.success()) return TransactionResult.success(added.balance(), concat(taken.transactions(), added.transactions()));
            returnTo(id, from, fromAmount, "exchange failed");
            return added;
        }
        if (!guard.allow(id, from, -fromAmount, TransactionKind.EXCHANGE) || !guard.allow(id, to, toAmount, TransactionKind.EXCHANGE))
            return TransactionResult.of(Status.CANCELLED);
        return change(id, account -> {
            long fromBalance = account.get(from), toBalance = account.get(to);
            if (fromBalance < fromAmount) return TransactionResult.of(Status.INSUFFICIENT_FUNDS, fromBalance);
            if (!account.fits(to, toAmount)) return TransactionResult.of(Status.MAX_BALANCE, toBalance);
            account.put(from, fromBalance - fromAmount);
            account.put(to, toBalance + toAmount);
            long now = System.currentTimeMillis();
            Transaction taken = record(new Transaction(Transaction.newId(), now, TransactionKind.EXCHANGE, from.id(), id, null, fromAmount,
                    fromBalance - fromAmount, 0, note, null, null));
            Transaction added = record(new Transaction(Transaction.newId(), now, TransactionKind.EXCHANGE, to.id(), null, id, toAmount,
                    0, toBalance + toAmount, note, null, null));
            return TransactionResult.success(toBalance + toAmount, List.of(taken, added));
        });
    }

    /** Gives a player their own money back. Nothing stops it: neither the maximum balance nor a cancelled change event. */
    private void returnTo(UUID id, Currency currency, long amount, String note) {
        guard.allow(id, currency, amount, TransactionKind.REFUND);
        TransactionResult result;
        if (currency.external()) {
            result = moveExternal(null, id, currency, amount, TransactionKind.REFUND, note, null);
        } else {
            result = change(id, account -> {
                long after = account.get(currency) + amount;
                account.put(currency, after);
                return TransactionResult.success(after, List.of(record(new Transaction(Transaction.newId(), System.currentTimeMillis(),
                        TransactionKind.REFUND, currency.id(), null, id, amount, 0, after, note, null, null))));
            });
        }
        if (!result.success()) logger.severe("Could not return " + CurrencyFormat.format(currency, amount) + " to " + id + " ("
                + note + "): " + result.status() + ". Give it by hand.");
    }

    /**
     * Undoes a transaction with the inverse one and marks the original as reversed. Refused when already
     * reversed or when the inverse would make a balance negative, unless {@code force} clamps it at zero.
     */
    public TransactionResult rollback(String id, boolean force) {
        synchronized (rollbackLock) {
            // The mark is looked up before storage is read: a save may write it and drop it from memory in between.
            if (reversals.containsKey(id)) return TransactionResult.of(Status.ALREADY_REVERSED);
            Transaction original = unsaved.get(id);
            try {
                if (original == null) original = io.call(() -> store.transaction(id));
            } catch (Exception failure) {
                logger.warning("Could not read transaction " + id + ": " + failure.getMessage());
                return TransactionResult.of(Status.UNAVAILABLE);
            }
            if (original == null) return TransactionResult.of(Status.NOT_FOUND);
            if (original.reversedBy() != null) return TransactionResult.of(Status.ALREADY_REVERSED);
            // The banknote still pays out, or already did: giving its money back as well would double it.
            if (original.kind() == TransactionKind.NOTE && original.to() == null) return TransactionResult.of(Status.NOT_REVERSIBLE);
            Currency currency = currencies.get(original.currency());
            if (currency == null) return TransactionResult.of(Status.UNKNOWN_CURRENCY);
            return move(original.to(), original.from(), currency, original.amount(), TransactionKind.ROLLBACK, "rollback " + id, id, force);
        }
    }

    /**
     * Moves every internal balance of {@code from} to {@code to} and leaves {@code from} at zero, one {@code MERGE}
     * transaction per currency. {@code work} moves what else the player owns; money and belongings change hands in one
     * database transaction. Fails without changes when any sum would pass the maximum.
     */
    public TransactionResult merge(UUID from, UUID to, EconomyStore.Work work) throws Exception {
        if (from.equals(to)) return TransactionResult.of(Status.SAME_ACCOUNT);
        List<Move> moves = new ArrayList<>();
        for (Currency currency : currencies.all())
            if (!currency.external()) moves.add(new Move(from, to, currency, Move.ALL, TransactionKind.MERGE, "merge", false, false));
        return settle(moves, work);
    }

    // ---- joined payments ------------------------------------------------------------------------------------

    /**
     * Makes a payment together with the storage change it belongs to. The payer is charged first, then balances, log
     * lines and {@code work} (may be null) are written in one database transaction, and only then the receivers get
     * the money. A refusal (not enough money, maximum balance, cancelled) changes nothing and does not run
     * {@code work}. When {@code work} or the disk fails, the payment is undone and the exception comes out here.
     *
     * <p>A currency kept by another plugin cannot take part in the database transaction: the other plugin moves the
     * money first and is asked to move it back when the write fails.
     */
    public TransactionResult settle(List<Move> moves, EconomyStore.Work work) throws Exception {
        return io.call(() -> settleNow(moves, null, work));
    }

    private TransactionResult settleNow(List<Move> moves, String externalId, EconomyStore.Work work) throws Exception {
        boolean external = false;
        for (Move move : moves) {
            if (move.currency() == null) return TransactionResult.of(Status.UNKNOWN_CURRENCY);
            if (move.amount() <= 0 && move.amount() != Move.ALL || move.from() == null && move.to() == null)
                return TransactionResult.of(Status.INVALID_AMOUNT);
            if (move.from() != null && move.from().equals(move.to())) return TransactionResult.of(Status.SAME_ACCOUNT);
            external |= move.currency().external();
        }
        for (Move move : moves) {
            if (move.amount() == Move.ALL) continue;
            if (move.from() != null && !guard.allow(move.from(), move.currency(), -move.amount(), move.kind()) && !move.giveBack())
                return TransactionResult.of(Status.CANCELLED);
            if (move.to() != null && !guard.allow(move.to(), move.currency(), move.amount(), move.kind()) && !move.giveBack())
                return TransactionResult.of(Status.CANCELLED);
        }
        if (external) return settleExternal(moves, externalId, work);
        List<Step> steps = new ArrayList<>();
        List<Transaction> logged = new ArrayList<>();
        TransactionResult result;
        do {
            Map<UUID, Account> involved = new TreeMap<>();
            for (Move move : moves) for (UUID id : new UUID[] {move.from(), move.to()}) {
                if (id == null || involved.containsKey(id)) continue;
                Account account = loadOrNull(id);
                if (account == null) return TransactionResult.of(Status.UNAVAILABLE);
                involved.put(id, account);
            }
            result = locked(involved.values(), () -> {
                for (Move move : moves) {
                    TransactionResult refused = apply(move, involved, externalId, steps, logged);
                    if (refused == null) continue;
                    undo(steps);
                    return refused.status() == Status.INSUFFICIENT_FUNDS
                            ? TransactionResult.of(refused.status(), involved.get(move.from()).get(move.currency())) : refused;
                }
                return TransactionResult.success(0, List.of());
            });
        } while (result == null);
        if (!result.success()) return result;
        try {
            write(logged, work);
        } catch (Throwable failure) {
            undo(steps);
            throw failure;
        }
        for (Step step : steps) {
            if (step.to() == null) continue;
            synchronized (step.to()) {
                step.to().arrive(step.currency(), step.amount());
            }
        }
        logged.forEach(this::tell);
        Transaction first = logged.isEmpty() ? null : logged.get(0);
        return TransactionResult.success(first == null ? 0 : first.from() != null ? first.fromAfter() : first.toAfter(), logged);
    }

    /** Takes one line's money and promises it to the receiver; null when done, else why not. Caller holds the locks. */
    private TransactionResult apply(Move move, Map<UUID, Account> involved, String externalId, List<Step> steps, List<Transaction> logged) {
        Account from = move.from() == null ? null : involved.get(move.from()), to = move.to() == null ? null : involved.get(move.to());
        Currency currency = move.currency();
        long amount = move.amount();
        if (from != null) {
            long has = from.get(currency);
            if (amount == Move.ALL) {
                from.put(currency, has);
                if (has <= 0) return null;
                amount = has;
            }
            if (has < amount) {
                if (!move.upTo()) return TransactionResult.of(Status.INSUFFICIENT_FUNDS, has);
                amount = has;
            }
        }
        if (to != null && !move.giveBack() && !to.fits(currency, amount)) {
            if (!move.upTo()) return TransactionResult.of(Status.MAX_BALANCE, to.get(currency));
            amount = to.room(currency);
        }
        if (amount <= 0) return null;
        if (from != null) from.put(currency, from.get(currency) - amount);
        if (to != null) to.reserve(currency, amount);
        steps.add(new Step(from, to, currency, amount));
        logged.add(new Transaction(Transaction.newId(), System.currentTimeMillis(), move.kind(), currency.id(), move.from(), move.to(), amount,
                from == null ? 0 : from.get(currency), to == null ? 0 : to.promised(currency), move.note(), logged.isEmpty() ? externalId : null, null));
        return null;
    }

    /** Puts everything a joined payment took or promised back; the payment never happened. */
    private static void undo(List<Step> steps) {
        for (int i = steps.size() - 1; i >= 0; i--) {
            Step step = steps.get(i);
            if (step.to() != null) synchronized (step.to()) {
                step.to().release(step.currency(), step.amount());
            }
            if (step.from() != null) synchronized (step.from()) {
                step.from().put(step.currency(), step.from().get(step.currency()) + step.amount());
            }
        }
        steps.clear();
    }

    private TransactionResult settleExternal(List<Move> moves, String externalId, EconomyStore.Work work) throws Exception {
        Currency currency = moves.get(0).currency();
        for (Move move : moves) if (!move.currency().id().equals(currency.id())) return TransactionResult.of(Status.FAILED);
        ExternalEconomy other = externals.get(currency.id());
        if (closed() || other == null || !other.available()) return TransactionResult.of(Status.UNAVAILABLE);
        List<Move> done = new ArrayList<>();
        List<Transaction> logged = new ArrayList<>();
        for (Move move : moves) {
            long amount = move.upTo() && move.from() != null ? Math.min(move.amount(), other.balance(move.from())) : move.amount();
            if (amount <= 0) continue;
            Move real = new Move(move.from(), move.to(), currency, amount, move.kind(), move.note(), move.giveBack(), false);
            if (move.from() != null && !take(other, move.from(), amount)) {
                undoExternal(other, done);
                return TransactionResult.of(Status.INSUFFICIENT_FUNDS, other.balance(move.from()));
            }
            if (move.to() != null && !add(other, move.to(), amount)) {
                if (move.from() != null) undoExternal(other, List.of(Move.take(move.from(), currency, amount, move.kind(), move.note())));
                undoExternal(other, done);
                return TransactionResult.of(Status.FAILED);
            }
            done.add(real);
            logged.add(new Transaction(Transaction.newId(), System.currentTimeMillis(), move.kind(), currency.id(), move.from(), move.to(), amount,
                    move.from() == null ? 0 : other.balance(move.from()), move.to() == null ? 0 : other.balance(move.to()), move.note(),
                    logged.isEmpty() ? externalId : null, null));
        }
        try {
            write(logged, work);
        } catch (Throwable failure) {
            undoExternal(other, done);
            throw failure;
        }
        logged.forEach(this::tell);
        Transaction first = logged.isEmpty() ? null : logged.get(0);
        return TransactionResult.success(first == null ? 0 : first.from() != null ? first.fromAfter() : first.toAfter(), logged);
    }

    private void undoExternal(ExternalEconomy other, List<Move> done) {
        for (int i = done.size() - 1; i >= 0; i--) {
            Move move = done.get(i);
            boolean taken = move.to() == null || take(other, move.to(), move.amount());
            if (!taken) logger.severe("Could not take back " + CurrencyFormat.format(move.currency(), move.amount()) + " from " + move.to()
                    + " after a failed payment (" + move.note() + "). Check it by hand.");
            if (move.from() != null && !add(other, move.from(), move.amount()))
                logger.severe("Could not return " + CurrencyFormat.format(move.currency(), move.amount()) + " to " + move.from()
                        + " after a failed payment (" + move.note() + "). Give it by hand.");
        }
    }

    /** Another plugin's economy may throw instead of answering; that counts as a refusal. */
    private boolean take(ExternalEconomy other, UUID id, long amount) {
        try {
            return other.withdraw(id, amount);
        } catch (RuntimeException | LinkageError failure) {
            logger.log(Level.WARNING, "The other economy plugin failed to withdraw from " + id, failure);
            return false;
        }
    }

    private boolean add(ExternalEconomy other, UUID id, long amount) {
        try {
            return other.deposit(id, amount);
        } catch (RuntimeException | LinkageError failure) {
            logger.log(Level.WARNING, "The other economy plugin failed to deposit to " + id, failure);
            return false;
        }
    }

    // ---- single changes -------------------------------------------------------------------------------------

    /** @param reverses the transaction this one undoes (its mark is stored with it), or null */
    private TransactionResult move(UUID from, UUID to, Currency currency, long amount, TransactionKind kind, String note,
                                   String reverses, boolean clamp) {
        if (currency == null) return TransactionResult.of(Status.UNKNOWN_CURRENCY);
        if (amount <= 0) return TransactionResult.of(Status.INVALID_AMOUNT);
        if (from == null && to == null) return TransactionResult.of(Status.INVALID_AMOUNT);
        if (from != null && from.equals(to)) return TransactionResult.of(Status.SAME_ACCOUNT);
        if (from != null && !guard.allow(from, currency, -amount, kind)) return TransactionResult.of(Status.CANCELLED);
        if (to != null && !guard.allow(to, currency, amount, kind)) return TransactionResult.of(Status.CANCELLED);
        if (currency.external()) return moveExternal(from, to, currency, amount, kind, note, reverses);
        while (true) {
            Account source = from == null ? null : loadOrNull(from);
            Account target = to == null ? null : loadOrNull(to);
            if (from != null && source == null || to != null && target == null) return TransactionResult.of(Status.UNAVAILABLE);
            TransactionResult result = locked(source == null ? List.of(target) : target == null ? List.of(source)
                    : source.id().compareTo(target.id()) < 0 ? List.of(source, target) : List.of(target, source), () -> {
                long fromBalance = source == null ? 0 : source.get(currency);
                long toBalance = target == null ? 0 : target.get(currency);
                long moved = amount;
                if (source != null && fromBalance < moved) {
                    if (!clamp || fromBalance <= 0) return TransactionResult.of(Status.INSUFFICIENT_FUNDS, fromBalance);
                    moved = fromBalance;
                }
                if (target != null && !target.fits(currency, moved)) {
                    if (!clamp || target.room(currency) <= 0) return TransactionResult.of(Status.MAX_BALANCE, toBalance);
                    moved = target.room(currency);
                }
                if (source != null) source.put(currency, fromBalance - moved);
                if (target != null) target.put(currency, toBalance + moved);
                Transaction logged = new Transaction(Transaction.newId(), System.currentTimeMillis(), kind, currency.id(), from, to, moved,
                        source == null ? 0 : fromBalance - moved, target == null ? 0 : toBalance + moved, note, null, null);
                mark(reverses, logged);
                record(logged);
                return TransactionResult.success(source != null ? fromBalance - moved : toBalance + moved, List.of(logged));
            });
            if (result == null) continue;
            result.transactions().forEach(this::tell);
            return result;
        }
    }

    private TransactionResult moveExternal(UUID from, UUID to, Currency currency, long amount, TransactionKind kind, String note,
                                           String reverses) {
        ExternalEconomy external = externals.get(currency.id());
        if (closed() || external == null || !external.available()) return TransactionResult.of(Status.UNAVAILABLE);
        if (from != null && !take(external, from, amount)) return TransactionResult.of(Status.INSUFFICIENT_FUNDS, external.balance(from));
        if (to != null && !add(external, to, amount)) {
            if (from != null) undoExternal(external, List.of(Move.take(from, currency, amount, kind, note)));
            return TransactionResult.of(Status.FAILED);
        }
        long fromAfter = from == null ? 0 : external.balance(from), toAfter = to == null ? 0 : external.balance(to);
        Transaction transaction = new Transaction(Transaction.newId(), System.currentTimeMillis(), kind, currency.id(), from, to,
                amount, fromAfter, toAfter, note, null, null);
        cut.readLock().lock();
        try {
            mark(reverses, transaction);
            record(transaction);
        } finally {
            cut.readLock().unlock();
        }
        tell(transaction);
        return TransactionResult.success(from != null ? fromAfter : toAfter, List.of(transaction));
    }

    /** Remembers that {@code reversal} undid a transaction, in the same step as the money, so both are saved together. */
    private void mark(String original, Transaction reversal) {
        if (original == null) return;
        reversals.put(original, reversal.id());
        unsaved.computeIfPresent(original, (key, value) -> value.withReversedBy(reversal.id()));
    }

    /** Queues a log line. The caller holds the read side of {@code cut}. */
    private Transaction record(Transaction transaction) {
        unsaved.put(transaction.id(), transaction);
        pending.add(transaction);
        return transaction;
    }

    /** Staff alerts must never break a payment that already happened. */
    private void tell(Transaction transaction) {
        try {
            listener.accept(transaction);
        } catch (RuntimeException failure) {
            logger.log(Level.WARNING, "A transaction listener failed", failure);
        }
    }

    private Account loadOrNull(UUID id) {
        try {
            return account(id);
        } catch (RuntimeException failure) {
            logger.warning(failure.getMessage());
            return null;
        }
    }

    /** Changes one account and tells the listener about what was logged. */
    private TransactionResult change(UUID id, java.util.function.Function<Account, TransactionResult> body) {
        while (true) {
            Account account = loadOrNull(id);
            if (account == null) return TransactionResult.of(Status.UNAVAILABLE);
            TransactionResult result = locked(List.of(account), () -> body.apply(account));
            if (result == null) continue;
            result.transactions().forEach(this::tell);
            return result;
        }
    }

    /**
     * Runs a change while no save takes its copies and while holding every monitor; {@code sorted} is in UUID order.
     * Null means an account was dropped from memory between the lookup and the lock: load it again, or the change
     * would be lost.
     */
    private TransactionResult locked(Collection<Account> sorted, Supplier<TransactionResult> body) {
        cut.readLock().lock();
        try {
            if (closed) return TransactionResult.of(Status.UNAVAILABLE);
            return monitors(sorted.toArray(Account[]::new), 0, body);
        } finally {
            cut.readLock().unlock();
        }
    }

    private static TransactionResult monitors(Account[] accounts, int next, Supplier<TransactionResult> body) {
        if (next < accounts.length) synchronized (accounts[next]) {
            return accounts[next].evicted() ? null : monitors(accounts, next + 1, body);
        }
        return body.get();
    }

    private boolean closed() {
        cut.readLock().lock();
        try {
            return closed;
        } finally {
            cut.readLock().unlock();
        }
    }

    private static List<Transaction> concat(List<Transaction> a, List<Transaction> b) {
        List<Transaction> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    // ---- log and persistence --------------------------------------------------------------------------------

    /** A logged transaction, including ones not written yet. Reads storage, so call it off the server threads. */
    public Transaction transaction(String id) throws Exception {
        String reversal = reversals.get(id);
        Transaction transaction = unsaved.get(id);
        if (transaction == null) transaction = io.call(() -> store.transaction(id));
        if (transaction != null && transaction.reversedBy() == null && reversal != null) transaction = transaction.withReversedBy(reversal);
        return transaction;
    }

    /** Transactions waiting to be written. */
    public int pendingCount() {
        return pending.size();
    }

    /**
     * Writes changed balances, new transactions and reversal marks in one storage transaction. On failure
     * everything stays queued for the next attempt; returns false then.
     */
    public boolean flush() {
        if (dirty.isEmpty() && pending.isEmpty() && reversals.isEmpty()) return true;
        try {
            io.call(() -> {
                write(List.of(), null);
                return null;
            });
            return true;
        } catch (Exception failure) {
            logger.warning("Could not save balances (will retry): " + failure.getMessage());
            return false;
        }
    }

    /**
     * Refuses every later change ({@code UNAVAILABLE}) and writes what is left. The plugin calls it once, as the last
     * thing before the database closes; a payment made after that could not be saved any more.
     */
    public boolean close() {
        cut.writeLock().lock();
        try {
            closed = true;
        } finally {
            cut.writeLock().unlock();
        }
        for (int attempt = 0; attempt < 3; attempt++) if (flush()) return true;
        logger.severe("The last save failed: " + dirty.size() + " balances and " + pending.size() + " transactions could not be written.");
        return false;
    }

    /**
     * One save: everything that waits, plus {@code joined} and {@code work}. Runs on DyMarket-IO only, so saves never
     * overlap and an older copy can never overwrite a newer one. On failure all of it except {@code joined} waits again.
     */
    private void write(List<Transaction> joined, EconomyStore.Work work) throws Exception {
        List<EconomyStore.AccountSnapshot> snapshots = new ArrayList<>();
        List<Account> taken = new ArrayList<>();
        List<Transaction> transactions = new ArrayList<>();
        Map<String, String> marks;
        cut.writeLock().lock();
        try {
            for (Account account : dirty) synchronized (account) {
                snapshots.add(new EconomyStore.AccountSnapshot(account.id(), account.name(), account.snapshot()));
                account.saving(true);
                account.dirty(false);
                taken.add(account);
            }
            for (Transaction next; (next = pending.poll()) != null; ) transactions.add(next);
            marks = new HashMap<>(reversals);
        } finally {
            cut.writeLock().unlock();
        }
        int waiting = transactions.size();
        transactions.addAll(joined);
        boolean saved = false;
        try {
            if (!snapshots.isEmpty() || !transactions.isEmpty() || !marks.isEmpty() || work != null) store.save(snapshots, transactions, marks, work);
            saved = true;
        } finally {
            if (saved) {
                for (Transaction transaction : transactions) unsaved.remove(transaction.id());
                marks.forEach(reversals::remove);
            } else {
                List<Transaction> later = new ArrayList<>();
                for (Transaction next; (next = pending.poll()) != null; ) later.add(next);
                pending.addAll(transactions.subList(0, waiting));
                pending.addAll(later);
            }
            for (Account account : taken) synchronized (account) {
                if (!saved) account.dirty(true);
                account.saving(false);
            }
        }
    }

    /**
     * Drops saved, idle accounts from memory once more than {@code max} are cached, oldest first. Runs on
     * DyMarket-IO. {@code keep} protects accounts of online players.
     */
    public void evictIdle(Predicate<UUID> keep, int max) {
        if (accounts.size() <= max) return;
        List<Account> candidates = new ArrayList<>(accounts.values());
        Map<Account, Long> used = new HashMap<>();
        for (Account account : candidates) used.put(account, account.lastAccess());
        candidates.sort(Comparator.comparingLong(used::get));
        for (Account account : candidates) {
            if (accounts.size() <= max) return;
            if (keep.test(account.id())) continue;
            synchronized (account) {
                // An account being written right now looks clean but is not on disk yet; if that write fails it
                // becomes dirty again, so it must stay in memory until the write is over.
                if (account.dirty() || account.saving() || account.awaiting()) continue;
                account.evict();
                accounts.remove(account.id(), account);
            }
        }
    }

    public int cachedCount() {
        return accounts.size();
    }

    /** UUIDs of cached accounts whose stored name matches, ignoring case (Locale.ROOT). */
    public UUID cachedByName(String name) {
        for (Account account : accounts.values())
            if (account.name() != null && account.name().equalsIgnoreCase(name)) return account.id();
        return null;
    }
}
