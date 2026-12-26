package dev.dymarket.economy;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What the economy needs from storage. Every method runs on the DyMarket-IO thread. */
public interface EconomyStore {
    record StoredAccount(String name, Map<String, Long> balances) { }

    record AccountSnapshot(UUID id, String name, Map<String, Long> balances) { }

    /** Storage changes that belong to a payment, such as marking a listing sold. An exception undoes everything. */
    @FunctionalInterface
    interface Work {
        void run() throws Exception;
    }

    /** Thrown by {@link Work} when what is being paid for changed in storage meanwhile: nothing is paid. */
    final class Superseded extends Exception {
        public Superseded(String message) {
            super(message, null, false, false);
        }
    }

    /** The stored account, or null when the player has none yet. */
    StoredAccount loadAccount(UUID id) throws Exception;

    boolean externalIdExists(String externalId) throws Exception;

    /** A logged transaction by id, or null. */
    Transaction transaction(String id) throws Exception;

    /**
     * Writes balances, new transactions and reversal marks and runs {@code work} (may be null), all in one database
     * transaction: either everything is stored or nothing is.
     */
    void save(List<AccountSnapshot> accounts, List<Transaction> transactions, Map<String, String> reversals, Work work) throws Exception;
}
