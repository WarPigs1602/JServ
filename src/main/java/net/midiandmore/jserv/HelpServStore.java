package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class HelpServStore {
    record DailyStats(String day, long lines, long words, long joins, long queueUses, long staffLines) {
    }

    record StaffRanking(String account, long staffLines) {
    }

    record Ticket(String channel, String account, long expiresAt, String message) {
    }

    record CensorEntry(String channel, String pattern, String type, String reason) {
    }

    record Term(String channel, String name, String description) {
    }

    record TermUsage(String name, long uses) {
    }

    private final Database database;

    HelpServStore(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_accounts ("
                    + "account_key VARCHAR(128) PRIMARY KEY, account_name VARCHAR(128) NOT NULL, "
                    + "level VARCHAR(16) NOT NULL, created BIGINT NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_channel_settings ("
                    + "channel_key VARCHAR(128) NOT NULL, setting VARCHAR(32) NOT NULL, "
                    + "value VARCHAR(1000) NOT NULL, PRIMARY KEY (channel_key, setting))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_channels ("
                    + "channel_key VARCHAR(128) PRIMARY KEY, channel_name VARCHAR(128) NOT NULL, "
                    + "enabled BOOLEAN NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_tickets ("
                    + "channel_key VARCHAR(128) NOT NULL, account_key VARCHAR(128) NOT NULL, "
                    + "account_name VARCHAR(128) NOT NULL, expires_at BIGINT NOT NULL, message VARCHAR(350) NOT NULL, "
                    + "PRIMARY KEY (channel_key, account_key))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_censors ("
                    + "channel_key VARCHAR(128) NOT NULL, pattern_key VARCHAR(350) NOT NULL, "
                    + "pattern VARCHAR(350) NOT NULL, type VARCHAR(16) NOT NULL, reason VARCHAR(350) NOT NULL, "
                    + "PRIMARY KEY (channel_key, pattern_key))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_stats ("
                    + "channel_key VARCHAR(128) NOT NULL, day_key VARCHAR(10) NOT NULL, "
                    + "account_key VARCHAR(128) NOT NULL, account_name VARCHAR(128) NOT NULL, "
                    + "lines BIGINT NOT NULL, words BIGINT NOT NULL, joins BIGINT NOT NULL, "
                    + "queue_uses BIGINT NOT NULL, staff_lines BIGINT NOT NULL, "
                    + "PRIMARY KEY (channel_key, day_key, account_key))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_terms ("
                    + "channel_key VARCHAR(128) NOT NULL, term_key VARCHAR(128) NOT NULL, "
                    + "term_name VARCHAR(128) NOT NULL, description VARCHAR(1000) NOT NULL, "
                    + "PRIMARY KEY (channel_key, term_key))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_helpserv_term_usage ("
                    + "channel_key VARCHAR(128) NOT NULL, term_key VARCHAR(128) NOT NULL, "
                    + "term_name VARCHAR(128) NOT NULL, use_count BIGINT NOT NULL, "
                    + "PRIMARY KEY (channel_key, term_key))");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize HelpServ storage", ex);
        }
    }

    Map<String, String> accounts() {
        Map<String, String> result = new LinkedHashMap<>();
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT account_name, level FROM jserv_helpserv_accounts ORDER BY account_key");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                result.put(key(rows.getString(1)), rows.getString(2));
            }
            return Map.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ accounts", ex);
        }
    }

    void seedAccounts(Map<String, String> accounts, long now) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_accounts (account_key, account_name, level, created) "
                                + "VALUES (?, ?, ?, ?) ON CONFLICT(account_key) DO NOTHING")) {
            for (Map.Entry<String, String> entry : accounts.entrySet()) {
                statement.setString(1, key(entry.getKey()));
                statement.setString(2, entry.getKey());
                statement.setString(3, entry.getValue());
                statement.setLong(4, now);
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to seed configured HelpServ accounts", ex);
        }
    }

    void setLevel(String account, String level, long now) {
        String normalized = key(account);
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_accounts (account_key, account_name, level, created) "
                                + "VALUES (?, ?, ?, ?) ON CONFLICT(account_key) DO UPDATE SET "
                                + "account_name = excluded.account_name, level = excluded.level")) {
            statement.setString(1, normalized);
            statement.setString(2, account);
            statement.setString(3, level);
            statement.setLong(4, now);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update HelpServ account " + account, ex);
        }
    }

    boolean delete(String account) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM jserv_helpserv_accounts WHERE account_key = ?")) {
            statement.setString(1, key(account));
            return statement.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to delete HelpServ account " + account, ex);
        }
    }

    List<String> supportChannels() {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT channel_name FROM jserv_helpserv_channels WHERE enabled = TRUE ORDER BY channel_key");
                ResultSet rows = statement.executeQuery()) {
            java.util.ArrayList<String> result = new java.util.ArrayList<>();
            while (rows.next()) {
                result.add(rows.getString(1));
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ support channels", ex);
        }
    }

    void seedSupportChannels(Iterable<String> channels) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_channels (channel_key, channel_name, enabled) "
                                + "VALUES (?, ?, TRUE) ON CONFLICT(channel_key) DO NOTHING")) {
            for (String channel : channels) {
                statement.setString(1, key(channel));
                statement.setString(2, channel);
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize HelpServ support channels", ex);
        }
    }

    void setSupportChannel(String channel, boolean enabled) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_channels (channel_key, channel_name, enabled) "
                                + "VALUES (?, ?, ?) ON CONFLICT(channel_key) DO UPDATE SET "
                                + "channel_name = excluded.channel_name, enabled = excluded.enabled")) {
            statement.setString(1, key(channel));
            statement.setString(2, channel);
            statement.setBoolean(3, enabled);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Unable to update HelpServ support channel " + channel, ex);
        }
    }

    Map<String, Map<String, String>> channelSettings() {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT channel_key, setting, value FROM jserv_helpserv_channel_settings");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                result.computeIfAbsent(rows.getString(1), ignored -> new LinkedHashMap<>())
                        .put(rows.getString(2), rows.getString(3));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ channel settings", ex);
        }
        Map<String, Map<String, String>> immutable = new LinkedHashMap<>();
        result.forEach((channel, settings) -> immutable.put(channel, Map.copyOf(settings)));
        return Map.copyOf(immutable);
    }

    void seedQueueChannels(Iterable<String> channels, Iterable<String> enabled) {
        java.util.Set<String> enabledChannels = new java.util.HashSet<>();
        enabled.forEach(channel -> enabledChannels.add(key(channel)));
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_channel_settings (channel_key, setting, value) "
                                + "VALUES (?, 'queue', ?) ON CONFLICT(channel_key, setting) DO NOTHING")) {
            for (String channel : channels) {
                statement.setString(1, key(channel));
                statement.setString(2, enabledChannels.contains(key(channel)) ? "on" : "off");
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize HelpServ queues", ex);
        }
    }

    void seedChannelCommands(Iterable<String> channels) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_channel_settings (channel_key, setting, value) "
                                + "VALUES (?, 'commands', 'on') ON CONFLICT(channel_key, setting) DO NOTHING")) {
            for (String channel : channels) {
                statement.setString(1, key(channel));
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize HelpServ channel commands", ex);
        }
    }

    void setChannelSetting(String channel, String setting, String value) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_channel_settings (channel_key, setting, value) "
                                + "VALUES (?, ?, ?) ON CONFLICT(channel_key, setting) DO UPDATE SET "
                                + "value = excluded.value")) {
            statement.setString(1, key(channel));
            statement.setString(2, setting);
            statement.setString(3, value);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Unable to update HelpServ setting " + setting + " for " + channel, ex);
        }
    }

    void setTicket(String channel, String account, long expiresAt, String message) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_tickets "
                                + "(channel_key, account_key, account_name, expires_at, message) "
                                + "VALUES (?, ?, ?, ?, ?) ON CONFLICT(channel_key, account_key) DO UPDATE SET "
                                + "account_name = excluded.account_name, expires_at = excluded.expires_at, "
                                + "message = excluded.message")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(account));
            statement.setString(3, account);
            statement.setLong(4, expiresAt);
            statement.setString(5, message);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to issue HelpServ ticket for " + account, ex);
        }
    }

    Ticket ticket(String channel, String account, long now) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT channel_key, account_name, expires_at, message FROM jserv_helpserv_tickets "
                                + "WHERE channel_key = ? AND account_key = ? AND expires_at > ?")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(account));
            statement.setLong(3, now);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? new Ticket(row.getString(1), row.getString(2), row.getLong(3), row.getString(4))
                        : null;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to check HelpServ ticket for " + account, ex);
        }
    }

    List<Ticket> tickets(String channel, long now) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT channel_key, account_name, expires_at, message FROM jserv_helpserv_tickets "
                                + "WHERE channel_key = ? AND expires_at > ? ORDER BY account_key")) {
            statement.setString(1, key(channel));
            statement.setLong(2, now);
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<Ticket> result = new java.util.ArrayList<>();
                while (rows.next()) {
                    result.add(new Ticket(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to list HelpServ tickets for " + channel, ex);
        }
    }

    boolean deleteTicket(String channel, String account) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM jserv_helpserv_tickets WHERE channel_key = ? AND account_key = ?")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(account));
            return statement.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to resolve HelpServ ticket for " + account, ex);
        }
    }

    List<CensorEntry> censors(String channel) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT channel_key, pattern, type, reason FROM jserv_helpserv_censors "
                                + "WHERE channel_key = ? ORDER BY pattern_key")) {
            statement.setString(1, key(channel));
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<CensorEntry> result = new java.util.ArrayList<>();
                while (rows.next()) {
                    result.add(new CensorEntry(
                            rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ censor entries for " + channel, ex);
        }
    }

    void addCensor(String channel, String pattern, String type, String reason) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_censors "
                                + "(channel_key, pattern_key, pattern, type, reason) VALUES (?, ?, ?, ?, ?)")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(pattern));
            statement.setString(3, pattern);
            statement.setString(4, type);
            statement.setString(5, reason);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to add HelpServ censor pattern for " + channel, ex);
        }
    }

    boolean deleteCensor(String channel, String pattern) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM jserv_helpserv_censors WHERE channel_key = ? AND pattern_key = ?")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(pattern));
            return statement.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to delete HelpServ censor pattern for " + channel, ex);
        }
    }

    void addStats(
            String channel, String day, String account, long lines, long words, long joins, long queueUses,
            long staffLines) {
        String accountName = account == null ? "" : account;
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_stats "
                                + "(channel_key, day_key, account_key, account_name, lines, words, joins, "
                                + "queue_uses, staff_lines) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                                + "ON CONFLICT(channel_key, day_key, account_key) DO UPDATE SET "
                                + "account_name = excluded.account_name, lines = lines + excluded.lines, "
                                + "words = words + excluded.words, joins = joins + excluded.joins, "
                                + "queue_uses = queue_uses + excluded.queue_uses, "
                                + "staff_lines = staff_lines + excluded.staff_lines")) {
            statement.setString(1, key(channel));
            statement.setString(2, day);
            statement.setString(3, accountName.isBlank() ? "" : key(accountName));
            statement.setString(4, accountName);
            statement.setLong(5, lines);
            statement.setLong(6, words);
            statement.setLong(7, joins);
            statement.setLong(8, queueUses);
            statement.setLong(9, staffLines);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to record HelpServ statistics for " + channel, ex);
        }
    }

    List<DailyStats> stats(String channel, String account, String sinceDay) {
        String sql = "SELECT day_key, SUM(lines), SUM(words), SUM(joins), SUM(queue_uses), SUM(staff_lines) "
                + "FROM jserv_helpserv_stats WHERE channel_key = ? AND day_key >= ?"
                + (account == null ? "" : " AND account_key = ?") + " GROUP BY day_key ORDER BY day_key DESC";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, sinceDay);
            if (account != null) {
                statement.setString(3, key(account));
            }
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<DailyStats> result = new java.util.ArrayList<>();
                while (rows.next()) {
                    result.add(new DailyStats(rows.getString(1), rows.getLong(2), rows.getLong(3),
                            rows.getLong(4), rows.getLong(5), rows.getLong(6)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ statistics for " + channel, ex);
        }
    }

    List<StaffRanking> topStaff(String channel, String sinceDay, int limit) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT account_name, SUM(staff_lines) FROM jserv_helpserv_stats "
                                + "WHERE channel_key = ? AND day_key >= ? AND account_key <> '' "
                                + "GROUP BY account_key, account_name ORDER BY SUM(staff_lines) DESC, account_key "
                                + "LIMIT ?")) {
            statement.setString(1, key(channel));
            statement.setString(2, sinceDay);
            statement.setInt(3, limit);
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<StaffRanking> result = new java.util.ArrayList<>();
                while (rows.next()) {
                    result.add(new StaffRanking(rows.getString(1), rows.getLong(2)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ staff ranking for " + channel, ex);
        }
    }

    List<Term> terms(String channel) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT channel_key, term_name, description FROM jserv_helpserv_terms "
                                + "WHERE channel_key = ? ORDER BY term_key")) {
            statement.setString(1, key(channel));
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<Term> result = new java.util.ArrayList<>();
                while (rows.next()) {
                    result.add(new Term(rows.getString(1), rows.getString(2), rows.getString(3)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ terms for " + channel, ex);
        }
    }

    void addTerm(String channel, String name, String description) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_terms (channel_key, term_key, term_name, description) "
                                + "VALUES (?, ?, ?, ?)")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(name));
            statement.setString(3, name);
            statement.setString(4, description);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to add HelpServ term " + name + " for " + channel, ex);
        }
    }

    boolean deleteTerm(String channel, String name) {
        try (Connection connection = database.open()) {
            int deleted;
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM jserv_helpserv_terms WHERE channel_key = ? AND term_key = ?")) {
                statement.setString(1, key(channel));
                statement.setString(2, key(name));
                deleted = statement.executeUpdate();
            }
            if (deleted > 0) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM jserv_helpserv_term_usage WHERE channel_key = ? AND term_key = ?")) {
                    statement.setString(1, key(channel));
                    statement.setString(2, key(name));
                    statement.executeUpdate();
                }
            }
            return deleted > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to delete HelpServ term " + name + " for " + channel, ex);
        }
    }

    void recordTermUse(String channel, String name) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO jserv_helpserv_term_usage (channel_key, term_key, term_name, use_count) "
                                + "VALUES (?, ?, ?, 1) ON CONFLICT(channel_key, term_key) "
                                + "DO UPDATE SET use_count = jserv_helpserv_term_usage.use_count + 1")) {
            statement.setString(1, key(channel));
            statement.setString(2, key(name));
            statement.setString(3, name);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to record HelpServ term usage for " + name, ex);
        }
    }

    List<TermUsage> termUsage(String channel) {
        try (Connection connection = database.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT term_name, use_count FROM jserv_helpserv_term_usage "
                                + "WHERE channel_key = ? ORDER BY use_count DESC, term_key LIMIT 10")) {
            statement.setString(1, key(channel));
            try (ResultSet rows = statement.executeQuery()) {
                java.util.ArrayList<TermUsage> result = new java.util.ArrayList<>();
                while (rows.next()) {
                    result.add(new TermUsage(rows.getString(1), rows.getLong(2)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load HelpServ term usage for " + channel, ex);
        }
    }

    private static String key(String account) {
        return account.toLowerCase(Locale.ROOT);
    }
}
