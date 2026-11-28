package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

final class JupeStore {
    static final long MAX_DURATION_SECONDS = 7 * 24 * 60 * 60;

    record Jupe(String server, String reason, long expiresAt, long lastModified, boolean active) {
    }

    private final Database database;

    JupeStore(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_jupes ("
                    + "server_key VARCHAR(255) PRIMARY KEY, server_name VARCHAR(255) NOT NULL, "
                    + "reason VARCHAR(512) NOT NULL, expires_at BIGINT NOT NULL, "
                    + "last_modified BIGINT NOT NULL, active BIGINT NOT NULL)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open jupe storage", ex);
        }
    }

    synchronized boolean add(
            String server, String reason, long expiresAt, long modifiedAt, boolean active, long now) {
        removeExpired(now);
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_jupes "
                                + "(server_key, server_name, reason, expires_at, last_modified, active) "
                                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(server_key) DO NOTHING")) {
            statement.setString(1, key(server));
            statement.setString(2, server);
            statement.setString(3, reason);
            statement.setLong(4, expiresAt);
            statement.setLong(5, modifiedAt);
            statement.setLong(6, active ? 1 : 0);
            return statement.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to add jupe", ex);
        }
    }

    synchronized Optional<Jupe> find(String server, long now) {
        removeExpired(now);
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT server_name, reason, expires_at, last_modified, active "
                                + "FROM jserv_jupes WHERE server_key = ?")) {
            statement.setString(1, key(server));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read jupe", ex);
        }
    }

    synchronized List<Jupe> list(long now) {
        removeExpired(now);
        List<Jupe> result = new ArrayList<>();
        try (Connection connection = database.open();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT server_name, reason, expires_at, last_modified, active "
                                + "FROM jserv_jupes ORDER BY server_key")) {
            while (rows.next()) {
                result.add(read(rows));
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to list jupes", ex);
        }
    }

    synchronized Optional<Jupe> setActive(String server, boolean active, long modifiedAt, long now) {
        Jupe current = find(server, now).orElse(null);
        if (current == null || current.active() == active) {
            return Optional.empty();
        }
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE jserv_jupes SET active = ?, last_modified = ? WHERE server_key = ?")) {
            statement.setLong(1, active ? 1 : 0);
            statement.setLong(2, modifiedAt);
            statement.setString(3, key(server));
            statement.executeUpdate();
            return Optional.of(new Jupe(current.server(), current.reason(), current.expiresAt(),
                    modifiedAt, active));
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update jupe", ex);
        }
    }

    synchronized void applyRemote(
            String server, String reason, long expiresAt, long modifiedAt, boolean active, long now) {
        Jupe current = find(server, now).orElse(null);
        if (current != null && current.lastModified() >= modifiedAt) {
            return;
        }
        String sql = "INSERT INTO jserv_jupes "
                + "(server_key, server_name, reason, expires_at, last_modified, active) VALUES (?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT(server_key) DO UPDATE SET server_name = excluded.server_name, "
                + "reason = excluded.reason, expires_at = excluded.expires_at, "
                + "last_modified = excluded.last_modified, active = excluded.active "
                + "WHERE excluded.last_modified > jserv_jupes.last_modified";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(server));
            statement.setString(2, server);
            statement.setString(3, reason);
            statement.setLong(4, expiresAt);
            statement.setLong(5, modifiedAt);
            statement.setLong(6, active ? 1 : 0);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to apply remote jupe", ex);
        }
    }

    private void removeExpired(long now) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM jserv_jupes WHERE expires_at <= ?")) {
            statement.setLong(1, now);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to remove expired jupes", ex);
        }
    }

    private static Jupe read(ResultSet rows) throws SQLException {
        return new Jupe(rows.getString(1), rows.getString(2), rows.getLong(3),
                rows.getLong(4), rows.getLong(5) != 0);
    }

    private static String key(String server) {
        return server.toLowerCase(Locale.ROOT);
    }
}
