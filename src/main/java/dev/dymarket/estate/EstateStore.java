package dev.dymarket.estate;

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
 * Estate listings and leases in DyMarket's SQLite file (tables {@code estate_listings} and {@code estate_leases}).
 * Uses the shared connection, so every method must run on the DyMarket-IO thread.
 */
public final class EstateStore implements EstateService.Storage {
    private static final String LISTING_COLUMNS = "id, owner, owner_name, world, chunks, type, price, currency, days, created, expires, status, tax";
    private static final String LEASE_COLUMNS = "id, listing_id, owner, owner_name, tenant, tenant_name, world, chunks, price, currency, days,"
            + " started, paid_until, autorenew, evicted, tax, status";

    private final SqliteStore store;
    private final Logger logger;

    public EstateStore(SqliteStore store, Logger logger) {
        this.store = store;
        this.logger = logger;
    }

    private Connection db() throws SQLException {
        Connection open = store.connection();
        if (open == null) throw new SQLException("The database is closed");
        return open;
    }

    /** Reads one row; a damaged one is skipped and kept, so it cannot turn the module off. */
    private <T> void read(ResultSet result, Row<T> row, List<T> into) throws SQLException {
        try {
            into.add(row.read(result));
        } catch (RuntimeException broken) {
            logger.log(Level.WARNING, "Estate row " + result.getString(1) + " is damaged in the database; it is skipped and kept", broken);
        }
    }

    private interface Row<T> {
        T read(ResultSet result) throws SQLException;
    }

    /** Adds the columns the estate module needs beyond the first schema (tax rate, owner name, eviction flag). */
    public void prepare() throws SQLException {
        addColumn("estate_listings", "tax", "INTEGER DEFAULT 0");
        addColumn("estate_leases", "tax", "INTEGER DEFAULT 0");
        addColumn("estate_leases", "owner_name", "TEXT");
        addColumn("estate_leases", "evicted", "INTEGER DEFAULT 0");
        try (Statement statement = db().createStatement()) {
            statement.execute("CREATE INDEX IF NOT EXISTS estate_listings_status ON estate_listings(status)");
            statement.execute("CREATE INDEX IF NOT EXISTS estate_leases_status ON estate_leases(status)");
        }
    }

    private void addColumn(String table, String column, String type) throws SQLException {
        boolean found = false;
        try (Statement statement = db().createStatement(); ResultSet result = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (result.next()) if (column.equalsIgnoreCase(result.getString("name"))) found = true;
        }
        if (!found) try (Statement statement = db().createStatement()) {
            statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        }
    }

    // ---- listings -------------------------------------------------------------------------------------------

    @Override
    public List<EstateListing> loadListings() throws SQLException {
        return loadOpenListings();
    }

    /** The highest numbered listing or lease id (they share one numbering); older ids were six random characters. */
    public long maxId() throws SQLException {
        String condition = "length(id) <> 6 OR id GLOB '*[01]*'";
        return Math.max(SqliteStore.maxNumericId(db(), "estate_listings", condition), SqliteStore.maxNumericId(db(), "estate_leases", condition));
    }

    private List<EstateListing> loadOpenListings() throws SQLException {
        List<EstateListing> list = new ArrayList<>();
        try (PreparedStatement statement = db().prepareStatement("SELECT " + LISTING_COLUMNS + " FROM estate_listings WHERE status IN (?, ?) ORDER BY created")) {
            statement.setString(1, EstateListing.Status.ACTIVE.name());
            statement.setString(2, EstateListing.Status.LEASED.name());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) read(result, EstateStore::readListing, list);
            }
        }
        return list;
    }

    @Override
    public EstateListing findListing(String id) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT " + LISTING_COLUMNS + " FROM estate_listings WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readListing(result) : null;
            }
        }
    }

    private static EstateListing readListing(ResultSet result) throws SQLException {
        return new EstateListing(result.getString(1), UUID.fromString(result.getString(2)), result.getString(3), result.getString(4),
                ChunkPos.decode(result.getString(5)), EstateListing.Type.parse(result.getString(6)), result.getLong(7), result.getString(8),
                result.getInt(9), result.getLong(10), result.getLong(11), result.getInt(13), EstateListing.Status.parse(result.getString(12)));
    }

    @Override
    public void insertListing(EstateListing listing) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("INSERT INTO estate_listings(" + LISTING_COLUMNS
                + ") VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, listing.id());
            statement.setString(2, listing.owner().toString());
            statement.setString(3, listing.ownerName());
            statement.setString(4, listing.world());
            statement.setString(5, ChunkPos.encode(listing.chunks()));
            statement.setString(6, listing.type().name());
            statement.setLong(7, listing.price());
            statement.setString(8, listing.currency());
            statement.setInt(9, listing.days());
            statement.setLong(10, listing.created());
            statement.setLong(11, listing.expires());
            statement.setString(12, listing.status().name());
            statement.setInt(13, listing.taxBasisPoints());
            statement.executeUpdate();
        }
    }

    @Override
    public boolean transitionListing(String id, EstateListing.Status from, EstateListing.Status to) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE estate_listings SET status = ? WHERE id = ? AND status = ?")) {
            statement.setString(1, to.name());
            statement.setString(2, id);
            statement.setString(3, from.name());
            return statement.executeUpdate() == 1;
        }
    }

    // ---- open deals -----------------------------------------------------------------------------------------

    @Override
    public void insertDeal(EstateService.Deal deal) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement(
                "INSERT INTO estate_deals(id, type, buyer, buyer_name, price, tax, currency, ts) VALUES(?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, deal.listingId());
            statement.setString(2, deal.type().name());
            statement.setString(3, deal.buyer().toString());
            statement.setString(4, deal.buyerName());
            statement.setLong(5, deal.price());
            statement.setLong(6, deal.tax());
            statement.setString(7, deal.currency());
            statement.setLong(8, deal.timestamp());
            statement.executeUpdate();
        }
    }

    @Override
    public boolean deleteDeal(String listingId) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("DELETE FROM estate_deals WHERE id = ?")) {
            statement.setString(1, listingId);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public List<EstateService.Deal> deals() throws SQLException {
        List<EstateService.Deal> list = new ArrayList<>();
        try (Statement statement = db().createStatement();
             ResultSet result = statement.executeQuery("SELECT id, type, buyer, buyer_name, price, tax, currency, ts FROM estate_deals ORDER BY ts")) {
            while (result.next()) read(result, row -> new EstateService.Deal(row.getString(1), EstateListing.Type.parse(row.getString(2)),
                    UUID.fromString(row.getString(3)), row.getString(4), row.getLong(5), row.getLong(6), row.getString(7), row.getLong(8)), list);
        }
        return list;
    }

    // ---- leases ---------------------------------------------------------------------------------------------

    @Override
    public List<Lease> loadLeases() throws SQLException {
        List<Lease> list = new ArrayList<>();
        try (PreparedStatement statement = db().prepareStatement("SELECT " + LEASE_COLUMNS + " FROM estate_leases WHERE status IN (?, ?) ORDER BY started")) {
            statement.setString(1, Lease.Status.ACTIVE.name());
            statement.setString(2, Lease.Status.GRACE.name());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) read(result, EstateStore::readLease, list);
            }
        }
        return list;
    }

    /** One lease in any status, or null. */
    public Lease findLease(String id) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT " + LEASE_COLUMNS + " FROM estate_leases WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readLease(result) : null;
            }
        }
    }

    private static Lease readLease(ResultSet result) throws SQLException {
        return new Lease(result.getString(1), result.getString(2), UUID.fromString(result.getString(3)), result.getString(4),
                UUID.fromString(result.getString(5)), result.getString(6), result.getString(7), ChunkPos.decode(result.getString(8)),
                result.getLong(9), result.getString(10), result.getInt(11), result.getLong(12), result.getLong(13), result.getInt(14) != 0,
                result.getInt(15) != 0, result.getInt(16), Lease.Status.parse(result.getString(17)));
    }

    @Override
    public void insertLease(Lease lease) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("INSERT INTO estate_leases(" + LEASE_COLUMNS
                + ") VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, lease.id());
            statement.setString(2, lease.listingId());
            statement.setString(3, lease.owner().toString());
            statement.setString(4, lease.ownerName());
            statement.setString(5, lease.tenant().toString());
            statement.setString(6, lease.tenantName());
            statement.setString(7, lease.world());
            statement.setString(8, ChunkPos.encode(lease.chunks()));
            statement.setLong(9, lease.price());
            statement.setString(10, lease.currency());
            statement.setInt(11, lease.days());
            statement.setLong(12, lease.started());
            statement.setLong(13, lease.paidUntil());
            statement.setInt(14, lease.autorenew() ? 1 : 0);
            statement.setInt(15, lease.evicted() ? 1 : 0);
            statement.setInt(16, lease.taxBasisPoints());
            statement.setString(17, lease.status().name());
            statement.executeUpdate();
        }
    }

    @Override
    public void updateLease(Lease lease) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement(
                "UPDATE estate_leases SET paid_until = ?, autorenew = ?, evicted = ?, status = ? WHERE id = ?")) {
            statement.setLong(1, lease.paidUntil());
            statement.setInt(2, lease.autorenew() ? 1 : 0);
            statement.setInt(3, lease.evicted() ? 1 : 0);
            statement.setString(4, lease.status().name());
            statement.setString(5, lease.id());
            if (statement.executeUpdate() != 1) throw new SQLException("Lease " + lease.id() + " is not stored");
        }
    }

    @Override
    public boolean renewLease(String id, long paidUntil) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE estate_leases SET paid_until = ?, status = 'ACTIVE'"
                + " WHERE id = ? AND status IN ('ACTIVE', 'GRACE') AND evicted = 0")) {
            statement.setLong(1, paidUntil);
            statement.setString(2, id);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public void endLease(String id) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE estate_leases SET status = 'ENDED' WHERE id = ?")) {
            statement.setString(1, id);
            statement.executeUpdate();
        }
    }
}
