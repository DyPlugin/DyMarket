package dev.dymarket.auction;

import dev.dymarket.storage.SqliteStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Auction listings and collection boxes in DyMarket's SQLite file (tables {@code auction_listings} and
 * {@code collect_box}). Uses the shared connection, so every method must run on the DyMarket-IO thread.
 */
public final class AuctionStore implements AuctionService.Storage {
    private static final String COLUMNS = "id, seller, seller_name, item, amount, price, currency, created, expires, status, buyer, tax";

    private static final String ENTRY = "id, owner, item, reason, ts, price, currency";

    private final SqliteStore store;
    private final Logger logger;

    public AuctionStore(SqliteStore store, Logger logger) {
        this.store = store;
        this.logger = logger;
    }

    private Connection db() throws SQLException {
        Connection open = store.connection();
        if (open == null) throw new SQLException("The database is closed");
        return open;
    }

    /** Adds the tax column to databases created before it existed. */
    public void prepare() throws SQLException {
        boolean found = false;
        try (Statement statement = db().createStatement(); ResultSet result = statement.executeQuery("PRAGMA table_info(auction_listings)")) {
            while (result.next()) if ("tax".equalsIgnoreCase(result.getString("name"))) found = true;
        }
        if (!found) try (Statement statement = db().createStatement()) {
            statement.execute("ALTER TABLE auction_listings ADD COLUMN tax INTEGER DEFAULT 0");
        }
    }

    /** The highest numbered listing id; ids from before 1.1.0-BETA were six random letters and digits 2-9. */
    public long maxListingId() throws SQLException {
        return SqliteStore.maxNumericId(db(), "auction_listings", "length(id) <> 6 OR id GLOB '*[01]*'");
    }

    @Override
    public List<Listing> loadActive() throws SQLException {
        List<Listing> list = new ArrayList<>();
        try (PreparedStatement statement = db().prepareStatement("SELECT " + COLUMNS + " FROM auction_listings WHERE status = ? ORDER BY created")) {
            statement.setString(1, ListingStatus.ACTIVE.name());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    try {
                        list.add(read(result));
                    } catch (RuntimeException broken) {
                        // One damaged row must not turn the auction house off. It stays stored for a repair by hand.
                        logger.log(Level.WARNING, "Auction listing " + result.getString(1) + " is damaged in the database; it is skipped and kept", broken);
                    }
                }
            }
        }
        return list;
    }

    /** One listing in any status, or null. */
    public Listing find(String id) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT " + COLUMNS + " FROM auction_listings WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? read(result) : null;
            }
        }
    }

    private static Listing read(ResultSet result) throws SQLException {
        String buyer = result.getString(11);
        return new Listing(result.getString(1), UUID.fromString(result.getString(2)), result.getString(3), result.getBytes(4),
                result.getInt(5), result.getLong(6), result.getString(7), result.getLong(8), result.getLong(9), result.getInt(12),
                ListingStatus.parse(result.getString(10)), buyer == null ? null : UUID.fromString(buyer));
    }

    @Override
    public void insert(Listing listing) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("INSERT INTO auction_listings(" + COLUMNS + ") VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, listing.id());
            statement.setString(2, listing.seller().toString());
            statement.setString(3, listing.sellerName());
            statement.setBytes(4, listing.item());
            statement.setInt(5, listing.amount());
            statement.setLong(6, listing.price());
            statement.setString(7, listing.currency());
            statement.setLong(8, listing.created());
            statement.setLong(9, listing.expires());
            statement.setString(10, listing.status().name());
            statement.setString(11, listing.buyer() == null ? null : listing.buyer().toString());
            statement.setInt(12, listing.taxBasisPoints());
            statement.executeUpdate();
        }
    }

    /** Changes the stored status only when it is still {@code from}; false when it was not. */
    boolean transition(String id, ListingStatus from, ListingStatus to, UUID buyer) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE auction_listings SET status = ?, buyer = ? WHERE id = ? AND status = ?")) {
            statement.setString(1, to.name());
            statement.setString(2, buyer == null ? null : buyer.toString());
            statement.setString(3, id);
            statement.setString(4, from.name());
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public long sell(String id, UUID buyer, String material, long time) throws Exception {
        long[] entry = {-1};
        store.transaction(() -> {
            try (PreparedStatement statement = db().prepareStatement(
                    "UPDATE auction_listings SET status = 'SOLD', buyer = ?, material = ?, sold = ? WHERE id = ? AND status = 'ACTIVE'")) {
                statement.setString(1, buyer.toString());
                statement.setString(2, material == null || material.isEmpty() ? null : material);
                statement.setLong(3, time);
                statement.setString(4, id);
                if (statement.executeUpdate() != 1) return;
            }
            entry[0] = boxFrom(id, buyer, CollectEntry.PURCHASE, time, false);
        });
        return entry[0];
    }

    @Override
    public List<AuctionService.Sale> sales(String material, String currency, long since, int limit) throws SQLException {
        List<AuctionService.Sale> list = new ArrayList<>();
        try (PreparedStatement statement = db().prepareStatement("SELECT price, amount FROM auction_listings WHERE material = ? AND status = 'SOLD'"
                + " AND currency = ? AND sold >= ? ORDER BY sold DESC LIMIT ?")) {
            statement.setString(1, material);
            statement.setString(2, currency);
            statement.setLong(3, since);
            statement.setInt(4, limit);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) list.add(new AuctionService.Sale(result.getLong(1), result.getInt(2)));
            }
        }
        return list;
    }

    @Override
    public boolean updatePrice(String id, long price) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE auction_listings SET price = ? WHERE id = ? AND status = 'ACTIVE'")) {
            statement.setLong(1, price);
            statement.setString(2, id);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public long transitionToCollect(String id, ListingStatus to, UUID owner, String reason, long timestamp) throws Exception {
        long[] entry = {-1};
        store.transaction(() -> {
            if (transition(id, ListingStatus.ACTIVE, to, null)) entry[0] = boxFrom(id, owner, reason, timestamp, true);
        });
        return entry[0];
    }

    /** Copies a listing's item into a collection box; {@code priced} keeps the price for /ah relist. Returns the entry id. */
    private long boxFrom(String id, UUID owner, String reason, long timestamp, boolean priced) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("INSERT INTO collect_box(owner, item, reason, ts, price, currency)"
                + " SELECT ?, item, ?, ?, " + (priced ? "price, currency" : "0, NULL") + " FROM auction_listings WHERE id = ? AND item IS NOT NULL",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, owner.toString());
            statement.setString(2, reason);
            statement.setLong(3, timestamp);
            statement.setString(4, id);
            if (statement.executeUpdate() != 1) throw new SQLException("Listing " + id + " has no item");
            return key(statement);
        }
    }

    private static long key(PreparedStatement statement) throws SQLException {
        try (ResultSet keys = statement.getGeneratedKeys()) {
            if (!keys.next()) throw new SQLException("The database gave no id for a collection box entry");
            return keys.getLong(1);
        }
    }

    @Override
    public long addCollect(UUID owner, byte[] item, String reason, long timestamp) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("INSERT INTO collect_box(owner, item, reason, ts) VALUES(?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, owner.toString());
            statement.setBytes(2, item);
            statement.setString(3, reason);
            statement.setLong(4, timestamp);
            statement.executeUpdate();
            return key(statement);
        }
    }

    @Override
    public List<CollectEntry> collectBox(UUID owner) throws SQLException {
        List<CollectEntry> list = new ArrayList<>();
        try (PreparedStatement statement = db().prepareStatement("SELECT " + ENTRY + " FROM collect_box WHERE owner = ? ORDER BY id")) {
            statement.setString(1, owner.toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) list.add(readEntry(result));
            }
        }
        return list;
    }

    private static CollectEntry readEntry(ResultSet result) throws SQLException {
        return new CollectEntry(result.getLong(1), UUID.fromString(result.getString(2)), result.getBytes(3), result.getString(4),
                result.getLong(5), result.getLong(6), result.getString(7));
    }

    @Override
    public int collectCount(UUID owner) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT COUNT(*) FROM collect_box WHERE owner = ?")) {
            statement.setString(1, owner.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        }
    }

    @Override
    public CollectEntry collectEntry(long id, UUID owner) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT " + ENTRY + " FROM collect_box WHERE id = ? AND owner = ?")) {
            statement.setLong(1, id);
            statement.setString(2, owner.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readEntry(result) : null;
            }
        }
    }

    @Override
    public boolean deleteCollect(long id) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("DELETE FROM collect_box WHERE id = ?")) {
            statement.setLong(1, id);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public void collectReason(long id, String reason) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE collect_box SET reason = ? WHERE id = ?")) {
            statement.setString(1, reason);
            statement.setLong(2, id);
            statement.executeUpdate();
        }
    }
}
