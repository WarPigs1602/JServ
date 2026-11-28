package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** SpamScan tables on the central database; account flags come from the ChanServ account store. */
final class SpamDatabase {
    private final Database database;
    private final ChanServStore accounts;

    SpamDatabase(Database database, ChanServStore accounts) throws SQLException {
        this.database = database;
        this.accounts = accounts;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_spamscan_channels ("
                    + "channel VARCHAR(255) PRIMARY KEY, lax BOOLEAN NOT NULL DEFAULT FALSE)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_spamscan_reasons ("
                    + "id " + database.autoIncrementKey() + ", reason VARCHAR(255))");
        }
    }

    List<String> channels() throws SQLException {
        List<String> channels = new ArrayList<>();
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT channel FROM jserv_spamscan_channels");
             ResultSet results = statement.executeQuery()) {
            while (results.next()) {
                channels.add(results.getString("channel"));
            }
        }
        return channels;
    }

    boolean isChannel(String channel) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM jserv_spamscan_channels WHERE channel = ?")) {
            statement.setString(1, channel);
            try (ResultSet results = statement.executeQuery()) {
                return results.next();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to check channel", ex);
        }
    }

    boolean isLax(String channel) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT lax FROM jserv_spamscan_channels WHERE channel = ?")) {
            statement.setString(1, channel);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() && results.getBoolean("lax");
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to check channel lax setting", ex);
        }
    }

    void addChannel(String channel) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO jserv_spamscan_channels (channel) VALUES (?)")) {
            statement.setString(1, channel);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to add channel", ex);
        }
    }

    void removeChannel(String channel) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM jserv_spamscan_channels WHERE channel = ?")) {
            statement.setString(1, channel);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to remove channel", ex);
        }
    }

    int flags(String account) {
        return (int) accounts.accountFlags(account);
    }

    int recordReason(String reason) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO jserv_spamscan_reasons (reason) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, reason);
            statement.executeUpdate();
            try (ResultSet results = statement.getGeneratedKeys()) {
                if (results.next()) {
                    return results.getInt(1);
                }
                throw new IllegalStateException("Reason insert did not return an ID");
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to record reason", ex);
        }
    }
}
