package dev.dymarket.note;

import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyService;
import dev.dymarket.economy.EconomyService.Move;
import dev.dymarket.economy.EconomyStore;
import dev.dymarket.economy.TransactionKind;
import dev.dymarket.economy.TransactionResult;

import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Banknotes: money taken out of an account and carried as an item. The value is a row in the database; the item only
 * carries the row's random serial. A serial pays out once, so a copied item is worth nothing.
 *
 * <p>States: WAITING (paid for, not in the player's hands yet), OPEN (handed over) and USED. Every change of state is
 * stored in the same database transaction as the money. A note that never reached its owner because the server stopped
 * is paid back when the owner joins. All methods run on DyMarket-IO.
 */
public final class NoteService {
    public enum Status { WAITING, OPEN, USED }

    public record Note(String id, UUID owner, String currency, long amount, long created, Status status) { }

    public interface Storage {
        void insert(Note note) throws Exception;

        /** The note with this serial, or null. */
        Note find(String id) throws Exception;

        /** WAITING to OPEN: the owner has the item. */
        void handed(String id) throws Exception;

        /** WAITING or OPEN to USED; false when it was used already. */
        boolean use(String id, UUID player, long time) throws Exception;

        List<Note> waiting(UUID owner) throws Exception;

        /** The value of every note that was not used yet. */
        long outstanding(String currency) throws Exception;

        boolean anyUnused() throws Exception;
    }

    public enum Result { OK, UNKNOWN, USED, UNKNOWN_CURRENCY, REFUSED, STORAGE_ERROR }

    /** {@code payment} is set for {@code REFUSED}. */
    public record Outcome(Result result, Note note, TransactionResult payment) {
        public boolean ok() { return result == Result.OK; }
    }

    private static final char[] LETTERS = "abcdefghjkmnpqrstuvwxyz23456789".toCharArray();

    private final Storage storage;
    private final EconomyService economy;
    private final Supplier<CurrencyRegistry> currencies;
    private final LongSupplier clock;
    private final Logger logger;
    private final SecureRandom random = new SecureRandom();
    /** Notes on their way into an inventory in this run; {@link #refundWaiting} leaves them alone. */
    private final Set<String> handing = ConcurrentHashMap.newKeySet();

    public NoteService(Storage storage, EconomyService economy, Supplier<CurrencyRegistry> currencies, LongSupplier clock, Logger logger) {
        this.storage = storage;
        this.economy = economy;
        this.currencies = currencies;
        this.clock = clock;
        this.logger = logger;
    }

    /** Takes the money and stores the note together. The caller hands the item over and then calls {@link #handed} or {@link #refund}. */
    public Outcome withdraw(UUID owner, Currency currency, long amount) {
        Note note = new Note(serial(), owner, currency.id(), amount, clock.getAsLong(), Status.WAITING);
        handing.add(note.id());
        try {
            TransactionResult paid = economy.settle(List.of(Move.take(owner, currency, amount, TransactionKind.NOTE, "note " + note.id())),
                    () -> storage.insert(note));
            if (paid.success()) return new Outcome(Result.OK, note, paid);
            handing.remove(note.id());
            return new Outcome(Result.REFUSED, note, paid);
        } catch (Exception failure) {
            handing.remove(note.id());
            logger.log(Level.WARNING, "Could not store a banknote of " + owner + "; nothing was taken", failure);
            return new Outcome(Result.STORAGE_ERROR, note, null);
        }
    }

    /** The owner has the item. When storing that fails the note is paid back on the next join, and the item is worth nothing then. */
    public void handed(Note note) {
        try {
            storage.handed(note.id());
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not mark banknote " + note.id() + " as handed over", failure);
        }
        handing.remove(note.id());
    }

    /** The item could not be handed over: the money goes back. When storing that fails it is tried again on the next join. */
    public boolean refund(Note note) {
        handing.remove(note.id());
        Currency currency = currencies.get().get(note.currency());
        if (currency == null) return false;
        try {
            return economy.settle(List.of(Move.giveBack(note.owner(), currency, note.amount(), TransactionKind.NOTE, "note " + note.id() + " refund")),
                    () -> use(note, note.owner())).success();
        } catch (EconomyStore.Superseded used) {
            return false;
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not pay banknote " + note.id() + " back (will retry on the next join)", failure);
            return false;
        }
    }

    /** Pays back notes that never reached this player; returns the ones paid. */
    public List<Note> refundWaiting(UUID owner) {
        try {
            List<Note> waiting = new java.util.ArrayList<>(storage.waiting(owner));
            waiting.removeIf(note -> handing.contains(note.id()) || !refund(note));
            return waiting;
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not read the waiting banknotes of " + owner, failure);
            return List.of();
        }
    }

    /** Pays a note to whoever holds it. The serial decides; the item's text does not count. */
    public Outcome redeem(String id, UUID player) {
        Note note;
        try {
            note = storage.find(id);
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not read banknote " + id, failure);
            return new Outcome(Result.STORAGE_ERROR, null, null);
        }
        if (note == null) return new Outcome(Result.UNKNOWN, null, null);
        if (note.status() == Status.USED) return new Outcome(Result.USED, note, null);
        Currency currency = currencies.get().get(note.currency());
        if (currency == null) return new Outcome(Result.UNKNOWN_CURRENCY, note, null);
        try {
            TransactionResult paid = economy.settle(List.of(Move.give(player, currency, note.amount(), TransactionKind.NOTE, "note " + id)),
                    () -> use(note, player));
            return new Outcome(paid.success() ? Result.OK : Result.REFUSED, note, paid);
        } catch (EconomyStore.Superseded used) {
            return new Outcome(Result.USED, note, null);
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not redeem banknote " + id + "; it is still valid", failure);
            return new Outcome(Result.STORAGE_ERROR, note, null);
        }
    }

    private void use(Note note, UUID player) throws Exception {
        if (!storage.use(note.id(), player, clock.getAsLong())) throw new EconomyStore.Superseded("banknote " + note.id() + " was used already");
    }

    public long outstanding(String currency) throws Exception {
        return storage.outstanding(currency);
    }

    /** True when notes of an earlier run may still be around, or when that cannot be read. */
    boolean anyUnused() {
        try {
            return storage.anyUnused();
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Could not read the banknotes", failure);
            return true;
        }
    }

    /** 16 random characters: a creative-mode player who writes serials onto items cannot guess a valid one. */
    private String serial() {
        StringBuilder text = new StringBuilder(16);
        for (int i = 0; i < 16; i++) text.append(LETTERS[random.nextInt(LETTERS.length)]);
        return text.toString();
    }
}
