package dev.dymarket.note;

import dev.dymarket.storage.SqliteStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Banknotes in the table {@code notes}. Uses the shared connection, so every method runs on the DyMarket-IO thread. */
public final class NoteStore implements NoteService.Storage {
    private static final String COLUMNS = "id, owner, currency, amount, created, status";

    private final SqliteStore store;

    public NoteStore(SqliteStore store) {
        this.store = store;
    }

    private Connection db() throws SQLException {
        Connection open = store.connection();
        if (open == null) throw new SQLException("The database is closed");
        return open;
    }

    @Override
    public void insert(NoteService.Note note) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("INSERT INTO notes(" + COLUMNS + ") VALUES(?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, note.id());
            statement.setString(2, note.owner().toString());
            statement.setString(3, note.currency());
            statement.setLong(4, note.amount());
            statement.setLong(5, note.created());
            statement.setString(6, note.status().name());
            statement.executeUpdate();
        }
    }

    @Override
    public NoteService.Note find(String id) throws SQLException {
        List<NoteService.Note> found = read("id = ?", id);
        return found.isEmpty() ? null : found.get(0);
    }

    @Override
    public List<NoteService.Note> waiting(UUID owner) throws SQLException {
        return read("status = 'WAITING' AND owner = ?", owner.toString());
    }

    private List<NoteService.Note> read(String where, String value) throws SQLException {
        List<NoteService.Note> list = new ArrayList<>();
        try (PreparedStatement statement = db().prepareStatement("SELECT " + COLUMNS + " FROM notes WHERE " + where)) {
            statement.setString(1, value);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) list.add(new NoteService.Note(result.getString(1), UUID.fromString(result.getString(2)), result.getString(3),
                        result.getLong(4), result.getLong(5), NoteService.Status.valueOf(result.getString(6))));
            }
        }
        return list;
    }

    @Override
    public void handed(String id) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("UPDATE notes SET status = 'OPEN' WHERE id = ? AND status = 'WAITING'")) {
            statement.setString(1, id);
            statement.executeUpdate();
        }
    }

    @Override
    public boolean use(String id, UUID player, long time) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement(
                "UPDATE notes SET status = 'USED', used_by = ?, used = ? WHERE id = ? AND status IN ('WAITING', 'OPEN')")) {
            statement.setString(1, player.toString());
            statement.setLong(2, time);
            statement.setString(3, id);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public long outstanding(String currency) throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT TOTAL(amount) FROM notes WHERE currency = ? AND status <> 'USED'")) {
            statement.setString(1, currency);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? (long) Math.min(Long.MAX_VALUE, result.getDouble(1)) : 0;
            }
        }
    }

    @Override
    public boolean anyUnused() throws SQLException {
        try (PreparedStatement statement = db().prepareStatement("SELECT 1 FROM notes WHERE status IN ('WAITING', 'OPEN') LIMIT 1");
             ResultSet result = statement.executeQuery()) {
            return result.next();
        }
    }
}
