package dev.dymarket.note;

import dev.dymarket.TestMoney;
import dev.dymarket.economy.Currency;
import dev.dymarket.economy.CurrencyRegistry;
import dev.dymarket.economy.EconomyService;
import dev.dymarket.economy.TransactionKind;
import dev.dymarket.economy.TransactionResult.Status;
import dev.dymarket.note.NoteService.Result;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Banknotes with the real economy and a real database file. */
class NoteServiceTest {
    static final Currency MONEY = new Currency("money", "Money", "Money", "$", false, 2, Locale.US, 0, 100_000, true, true, "internal");
    static final Logger LOGGER = Logger.getLogger("notes-test");

    @TempDir File folder;
    SqliteStore store;
    IoThread io;
    EconomyService economy;
    NoteService notes;
    final UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();

    @BeforeEach void open() throws Exception {
        LOGGER.setLevel(Level.OFF);
        store = new SqliteStore(new File(folder, "data.db"), LOGGER);
        io = new IoThread(LOGGER);
        store.open();
        economy = new EconomyService(store, io, new CurrencyRegistry(List.of(MONEY)), LOGGER);
        notes = service();
        assertTrue(economy.set(alice, MONEY, 10_000, null).success());
        economy.balance(bob, MONEY);
        assertTrue(economy.flush());
    }

    @AfterEach void close() {
        io.shutdown(() -> { economy.close(); store.close(); });
    }

    private NoteService service() {
        return new NoteService(new NoteStore(store), economy, economy::currencies, System::currentTimeMillis, LOGGER);
    }

    /** What accounts and unused notes hold together on disk; this never changes. */
    private long worth() throws Exception {
        return TestMoney.accounts(folder, "money") + TestMoney.onDisk(folder, "SELECT COALESCE(SUM(amount), 0) FROM notes WHERE status <> 'USED'");
    }

    @Test void aNoteTakesTheMoneyAndPaysItOnce() throws Exception {
        assertFalse(notes.anyUnused());
        NoteService.Outcome made = notes.withdraw(alice, MONEY, 4_000);
        assertTrue(notes.anyUnused());
        assertEquals(Result.OK, made.result());
        assertEquals(6_000, economy.balance(alice, MONEY));
        assertEquals(6_000, TestMoney.accounts(folder, "money"), "the payment is on disk before the item exists");
        assertEquals(10_000, worth());
        notes.handed(made.note());
        assertEquals(4_000, notes.outstanding("money"));
        assertEquals(Result.OK, notes.redeem(made.note().id(), bob).result(), "whoever holds it may pay it in");
        assertEquals(4_000, economy.balance(bob, MONEY));
        assertEquals(Result.USED, notes.redeem(made.note().id(), bob).result(), "a copied item is worth nothing");
        assertEquals(4_000, economy.balance(bob, MONEY));
        assertEquals(10_000, worth());
        assertEquals(0, notes.outstanding("money"));
        assertFalse(notes.anyUnused());
        assertEquals(Result.UNKNOWN, notes.redeem("forged", bob).result());
    }

    @Test void aNoteThatCannotBeStoredTakesNothing() throws Exception {
        TestMoney.breakTable(store.connection(), "notes", "INSERT");
        assertEquals(Result.STORAGE_ERROR, notes.withdraw(alice, MONEY, 4_000).result());
        assertEquals(10_000, economy.balance(alice, MONEY));
        assertEquals(10_000, worth());
        NoteService.Outcome tooMuch = notes.withdraw(alice, MONEY, 10_001);
        assertEquals(Result.REFUSED, tooMuch.result());
        assertEquals(Status.INSUFFICIENT_FUNDS, tooMuch.payment().status());
    }

    @Test void aNoteThatNeverReachedThePlayerIsPaidBackOnTheNextJoin() throws Exception {
        NoteService.Note note = notes.withdraw(alice, MONEY, 4_000).note();
        assertTrue(notes.refundWaiting(alice).isEmpty(), "it is being handed over right now");
        NoteService afterCrash = service();
        assertTrue(afterCrash.refundWaiting(bob).isEmpty());
        assertEquals(1, afterCrash.refundWaiting(alice).size());
        assertEquals(10_000, economy.balance(alice, MONEY));
        assertTrue(afterCrash.refundWaiting(alice).isEmpty(), "once");
        assertEquals(Result.USED, afterCrash.redeem(note.id(), alice).result(), "an item that turns up later is worth nothing");
        assertEquals(10_000, worth());
    }

    @Test void aFullInventoryGivesTheMoneyBackEvenAboveTheMaximum() throws Exception {
        NoteService.Note note = notes.withdraw(alice, MONEY, 4_000).note();
        assertTrue(economy.set(alice, MONEY, 100_000, null).success());
        assertTrue(notes.refund(note));
        assertEquals(104_000, economy.balance(alice, MONEY));
        assertFalse(notes.refund(note), "once");
        assertEquals(104_000, economy.balance(alice, MONEY));
    }

    @Test void aRefusedOrFailedRedeemKeepsTheNoteValid() throws Exception {
        NoteService.Note note = notes.withdraw(alice, MONEY, 4_000).note();
        notes.handed(note);
        assertTrue(economy.set(bob, MONEY, 99_000, null).success());
        NoteService.Outcome full = notes.redeem(note.id(), bob);
        assertEquals(Result.REFUSED, full.result());
        assertEquals(Status.MAX_BALANCE, full.payment().status());
        TestMoney.breakTable(store.connection(), "notes", "UPDATE");
        assertEquals(Result.STORAGE_ERROR, notes.redeem(note.id(), alice).result());
        assertEquals(6_000, economy.balance(alice, MONEY), "no money without the used mark");
        TestMoney.repair(store.connection(), "notes");
        assertEquals(Result.OK, notes.redeem(note.id(), alice).result());
        assertEquals(10_000, economy.balance(alice, MONEY));
    }

    @Test void twoPlayersWithCopiesOfOneNoteGetItOnce() throws Exception {
        NoteService.Note note = notes.withdraw(alice, MONEY, 4_000).note();
        notes.handed(note);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger paid = new AtomicInteger();
        for (int i = 0; i < 40; i++) {
            UUID who = i % 2 == 0 ? alice : bob;
            pool.submit(() -> { if (io.submit(() -> notes.redeem(note.id(), who)).join().ok()) paid.incrementAndGet(); });
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        assertEquals(1, paid.get());
        assertEquals(10_000, economy.balance(alice, MONEY) + economy.balance(bob, MONEY));
    }

    @Test void undoingAWithdrawalWouldDoubleTheMoneySoItIsRefused() throws Exception {
        long before = economy.balance(alice, MONEY);
        NoteService.Outcome made = notes.withdraw(alice, MONEY, 4_000);
        notes.handed(made.note());
        String id = made.payment().transaction().id();
        assertEquals(dev.dymarket.economy.TransactionResult.Status.NOT_REVERSIBLE, economy.rollback(id, true).status());
        assertEquals(before - 4_000, economy.balance(alice, MONEY));
        NoteService.Outcome paid = notes.redeem(made.note().id(), bob);
        assertTrue(economy.rollback(paid.payment().transaction().id(), false).success(), "a paid out note can be taken back from the player");
        assertEquals(dev.dymarket.economy.TransactionResult.Status.NOT_REVERSIBLE, economy.rollback(id, true).status());
    }

    @Test void notesAreInTheLogAndTheReport() throws Exception {
        NoteService.Note note = notes.withdraw(alice, MONEY, 4_000).note();
        notes.handed(note);
        notes.redeem(note.id(), bob);
        assertEquals(TransactionKind.NOTE, store.transactions(bob, 0, 1).get(0).kind());
        assertEquals(new SqliteStore.KindTotal(TransactionKind.NOTE, 2, 4_000, 4_000, 0),
                store.totalsSince("money", 0).stream().filter(total -> total.kind() == TransactionKind.NOTE).findFirst().orElseThrow());
    }
}
