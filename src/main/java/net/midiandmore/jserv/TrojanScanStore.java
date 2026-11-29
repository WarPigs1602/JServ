package net.midiandmore.jserv;

import com.google.re2j.Pattern;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Worms, phrases, channels, staff and hit history of TrojanScan (the tables of the newserv module). */
final class TrojanScanStore {
    private static final Logger LOG = Logger.getLogger(TrojanScanStore.class.getName());
    static final String DEFAULT_VERSION_REPLY = "mIRC v6.35 Khaled Mardam-Bey";

    // Bits of the user level, as stored by the original module.
    static final int CAT = 0x02;
    static final int WEBSITE = 0x04;
    static final int STAFF = 0x08;
    static final int TEAMLEADER = 0x10;
    static final int DEVELOPER = 0x20;

    record Worm(int id, String name, boolean glineHost, boolean glineUser, boolean monitor, boolean hasData,
            boolean hitPriv, boolean hitChans, boolean epidemic) {
    }

    record Phrase(int id, Pattern regex, Worm worm) {
    }

    record DbChannel(String name, boolean exempt) {
    }

    record Rules(List<DbChannel> channels, Map<Integer, Worm> worms, List<Phrase> phrases) {
    }

    record UserRow(String authname, int level) {
    }

    private final Database database;

    TrojanScanStore(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            String key = database.autoIncrementKey();
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_worms (id " + key
                    + ", wormname TEXT NOT NULL, glinetype INTEGER NOT NULL DEFAULT 2, data TEXT, "
                    + "hitmsgs INTEGER NOT NULL DEFAULT 1, hitchans INTEGER NOT NULL DEFAULT 0, "
                    + "epidemic INTEGER NOT NULL DEFAULT 0, privinfo TEXT)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_phrases (id " + key
                    + ", wormid INTEGER NOT NULL, phrase TEXT NOT NULL, priority INTEGER NOT NULL DEFAULT 0, "
                    + "dateadded BIGINT NOT NULL DEFAULT 0, disabled INTEGER NOT NULL DEFAULT 0)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_channels (id " + key
                    + ", channel VARCHAR(64) NOT NULL, exempt INTEGER NOT NULL DEFAULT 0)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_users (id " + key
                    + ", authname VARCHAR(64) NOT NULL, authlevel INTEGER NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_hits (id " + key
                    + ", nickname VARCHAR(64) NOT NULL, ident VARCHAR(64) NOT NULL, host VARCHAR(128) NOT NULL, "
                    + "phrase INTEGER NOT NULL, ts BIGINT NOT NULL, messagetype VARCHAR(1) NOT NULL, "
                    + "glined INTEGER NOT NULL DEFAULT 1)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_trojanscan_hits_host "
                    + "ON jserv_trojanscan_hits (host)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_logs (id " + key
                    + ", userid INTEGER NOT NULL, act TEXT NOT NULL, description TEXT NOT NULL, ts BIGINT NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_settings ("
                    + "setting VARCHAR(255) PRIMARY KEY, value VARCHAR(255) NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trojanscan_unknownlog (id " + key
                    + ", data TEXT NOT NULL, usermask VARCHAR(160) NOT NULL, ts BIGINT NOT NULL)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open TrojanScan storage", ex);
        }
        defaultSetting("rehash", "0");
        defaultSetting("changed", "0");
        defaultSetting("versionreply", DEFAULT_VERSION_REPLY);
    }

    private void defaultSetting(String setting, String value) {
        if (!settings().containsKey(setting)) {
            setSetting(setting, value);
        }
    }

    // ----------------------------------------------------------------- settings

    Map<String, String> settings() {
        Map<String, String> result = new HashMap<>();
        try (Connection connection = database.open(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT setting, value FROM jserv_trojanscan_settings")) {
            while (rows.next()) {
                result.put(rows.getString(1), rows.getString(2).replaceAll("[\\r\\n]", "!"));
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to read the TrojanScan settings", ex);
        }
        return result;
    }

    void setSetting(String setting, String value) {
        try (Connection connection = database.open();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_trojanscan_settings WHERE setting = ?");
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO jserv_trojanscan_settings (setting, value) VALUES (?, ?)")) {
            delete.setString(1, setting);
            delete.executeUpdate();
            insert.setString(1, setting);
            insert.setString(2, value);
            insert.executeUpdate();
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to save the TrojanScan setting " + setting, ex);
        }
    }

    // ------------------------------------------------------------------- rules

    Rules loadRules() {
        List<DbChannel> channels = new ArrayList<>();
        Map<Integer, Worm> worms = new LinkedHashMap<>();
        List<Phrase> phrases = new ArrayList<>();
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT channel, exempt FROM jserv_trojanscan_channels")) {
                while (rows.next()) {
                    channels.add(new DbChannel(rows.getString(1).replaceAll("[\\r\\n]", "!"), rows.getInt(2) == 1));
                }
            }
            try (ResultSet rows = statement.executeQuery("SELECT id, wormname, glinetype, data, hitmsgs, hitchans, "
                    + "epidemic FROM jserv_trojanscan_worms")) {
                while (rows.next()) {
                    int type = rows.getInt(3);
                    String data = rows.getString(4);
                    worms.put(rows.getInt(1), new Worm(rows.getInt(1), rows.getString(2).replaceAll("[\\r\\n]", "!"),
                            type == 1, type == 0, type == 2, data != null && !data.isEmpty(), rows.getInt(5) == 1,
                            rows.getInt(6) == 1, rows.getInt(7) == 1));
                }
            }
            try (ResultSet rows = statement.executeQuery("SELECT id, phrase, wormid FROM jserv_trojanscan_phrases "
                    + "WHERE disabled = 0 ORDER BY priority DESC, id")) {
                while (rows.next()) {
                    Worm worm = worms.get(rows.getInt(3));
                    if (worm == null) {
                        continue;
                    }
                    try {
                        phrases.add(new Phrase(rows.getInt(1),
                                Pattern.compile(rows.getString(2), Pattern.CASE_INSENSITIVE), worm));
                    } catch (RuntimeException ex) {
                        LOG.log(Level.WARNING, "Error compiling TrojanScan expression {0}: {1}",
                                new Object[] {rows.getInt(1), ex.getMessage()});
                    }
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to load the TrojanScan rules", ex);
        }
        setSetting("rehash", "0");
        return new Rules(List.copyOf(channels), Map.copyOf(worms), List.copyOf(phrases));
    }

    /** Returns the new worm id. */
    int addWorm(String name) {
        return insert("INSERT INTO jserv_trojanscan_worms (wormname, glinetype, hitmsgs, hitchans, epidemic) "
                + "VALUES (?, 2, 1, 0, 0)", name);
    }

    boolean updateWorm(int id, String column, Object value) {
        return update("UPDATE jserv_trojanscan_worms SET " + column + " = ? WHERE id = ?", value, id);
    }

    boolean deleteWorm(int id) {
        update("DELETE FROM jserv_trojanscan_phrases WHERE wormid = ?", id);
        return update("DELETE FROM jserv_trojanscan_worms WHERE id = ?", id);
    }

    int addPhrase(int wormId, String phrase) {
        return insert("INSERT INTO jserv_trojanscan_phrases (wormid, phrase, dateadded) VALUES (" + wormId
                + ", ?, " + Instant.now().getEpochSecond() + ")", phrase);
    }

    boolean deletePhrase(int id) {
        return update("DELETE FROM jserv_trojanscan_phrases WHERE id = ?", id);
    }

    int addChannel(String channel, boolean exempt) {
        update("DELETE FROM jserv_trojanscan_channels WHERE LOWER(channel) = ?", channel.toLowerCase(Locale.ROOT));
        return insert("INSERT INTO jserv_trojanscan_channels (channel, exempt) VALUES (?, " + (exempt ? 1 : 0)
                + ")", channel);
    }

    boolean deleteChannel(String channel) {
        return update("DELETE FROM jserv_trojanscan_channels WHERE LOWER(channel) = ?",
                channel.toLowerCase(Locale.ROOT));
    }

    /** One line per phrase of the worm (or of every worm when the id is 0). */
    List<String> describePhrases(int wormId) {
        List<String> lines = new ArrayList<>();
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement("SELECT id, wormid, phrase, priority, disabled "
                     + "FROM jserv_trojanscan_phrases WHERE (? = 0 OR wormid = ?) ORDER BY wormid, id LIMIT 200")) {
            statement.setInt(1, wormId);
            statement.setInt(2, wormId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    lines.add("#" + rows.getInt(1) + " worm " + rows.getInt(2) + " priority " + rows.getInt(4)
                            + (rows.getInt(5) == 1 ? " (disabled)" : "") + ": " + rows.getString(3));
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to list the TrojanScan phrases", ex);
        }
        return lines;
    }

    // ------------------------------------------------------------------- users

    /** The level flags of the account, or -1 if there is no such user. */
    int userLevel(String authname) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT authlevel FROM jserv_trojanscan_users WHERE LOWER(authname) = ?")) {
            statement.setString(1, authname.toLowerCase(Locale.ROOT));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getInt(1) : -1;
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to read the TrojanScan user " + authname, ex);
            return -1;
        }
    }

    int userId(String authname) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM jserv_trojanscan_users WHERE LOWER(authname) = ?")) {
            statement.setString(1, authname.toLowerCase(Locale.ROOT));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        } catch (SQLException ex) {
            return 0;
        }
    }

    boolean noUsers() {
        return users().isEmpty();
    }

    List<UserRow> users() {
        List<UserRow> users = new ArrayList<>();
        try (Connection connection = database.open(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT authname, authlevel FROM jserv_trojanscan_users ORDER BY authlevel DESC, authname")) {
            while (rows.next()) {
                users.add(new UserRow(rows.getString(1), rows.getInt(2)));
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to list the TrojanScan users", ex);
        }
        return users;
    }

    void addUser(String authname, int level) {
        insert("INSERT INTO jserv_trojanscan_users (authname, authlevel) VALUES (?, " + level + ")", authname);
    }

    void setUserLevel(String authname, int level) {
        update("UPDATE jserv_trojanscan_users SET authlevel = ? WHERE LOWER(authname) = ?", level,
                authname.toLowerCase(Locale.ROOT));
    }

    void deleteUser(String authname) {
        update("DELETE FROM jserv_trojanscan_users WHERE LOWER(authname) = ?", authname.toLowerCase(Locale.ROOT));
    }

    // -------------------------------------------------------------------- logs

    void log(int userId, String act, String description) {
        update("INSERT INTO jserv_trojanscan_logs (userid, act, description, ts) VALUES (?, ?, ?, ?)", userId, act,
                description, Instant.now().getEpochSecond());
    }

    int hitCount(String host, boolean glined) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM jserv_trojanscan_hits WHERE glined = ? AND host = ?")) {
            statement.setInt(1, glined ? 1 : 0);
            statement.setString(2, host);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to count the TrojanScan hits", ex);
            return 0;
        }
    }

    void addHit(String nick, String ident, String host, int phrase, char type, boolean glined) {
        update("INSERT INTO jserv_trojanscan_hits (nickname, ident, host, phrase, ts, messagetype, glined) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", nick, ident, host, phrase, Instant.now().getEpochSecond(),
                String.valueOf(type), glined ? 1 : 0);
    }

    void addUnknown(String text, String userMask) {
        update("INSERT INTO jserv_trojanscan_unknownlog (data, usermask, ts) VALUES (?, ?, ?)", text, userMask,
                Instant.now().getEpochSecond());
    }

    void purgeUnknown(long before) {
        update("DELETE FROM jserv_trojanscan_unknownlog WHERE ts < ?", before);
    }

    // ----------------------------------------------------------------- helpers

    private int insert(String sql, Object... parameters) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(statement, parameters);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                return keys.next() ? keys.getInt(1) : 0;
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "TrojanScan statement failed", ex);
            return 0;
        }
    }

    private boolean update(String sql, Object... parameters) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            return statement.executeUpdate() > 0;
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "TrojanScan statement failed", ex);
            return false;
        }
    }

    private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
        for (int index = 0; index < parameters.length; index++) {
            statement.setObject(index + 1, parameters[index]);
        }
    }
}
