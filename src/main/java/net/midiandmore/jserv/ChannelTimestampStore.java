package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.OptionalLong;

/** Persists the channel timestamp that services use for their own channel bursts. */
class ChannelTimestampStore {
    static final ChannelTimestampStore NONE = new ChannelTimestampStore(null);

    private final Database database;

    ChannelTimestampStore(Database database) {
        this.database = database;
        if (database == null) {
            return;
        }
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_channel_timestamps ("
                    + "channel_key VARCHAR(128) PRIMARY KEY, timestamp BIGINT NOT NULL)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not initialize channel timestamp storage", ex);
        }
    }

    OptionalLong get(String channel) {
        if (database == null) {
            return OptionalLong.empty();
        }
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT timestamp FROM jserv_channel_timestamps WHERE channel_key = ?")) {
            statement.setString(1, channel.toLowerCase(Locale.ROOT));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? OptionalLong.of(result.getLong(1)) : OptionalLong.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not read channel timestamp", ex);
        }
    }

    void save(String channel, long timestamp) {
        if (database == null) {
            return;
        }
        String key = channel.toLowerCase(Locale.ROOT);
        try (Connection connection = database.open()) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE jserv_channel_timestamps SET timestamp = ? WHERE channel_key = ?")) {
                update.setLong(1, timestamp);
                update.setString(2, key);
                if (update.executeUpdate() != 0) {
                    return;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO jserv_channel_timestamps (channel_key, timestamp) VALUES (?, ?)")) {
                insert.setString(1, key);
                insert.setLong(2, timestamp);
                insert.executeUpdate();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not save channel timestamp", ex);
        }
    }
}
