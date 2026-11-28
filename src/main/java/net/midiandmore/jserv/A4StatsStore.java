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

final class A4StatsStore {
    record Channel(String name, int privacy) {
    }

    List<UserMatch> findUsers(String channel, String pattern, int limit) {
        String sql = "SELECT account_name, current_nick, seen, lines FROM jserv_a4stats_users "
                + "WHERE channel_key = ? AND (lines > 5 OR account_id != 0) "
                + "AND (LOWER(account_name) LIKE LOWER(?) ESCAPE '\\' "
                + "OR LOWER(current_nick) LIKE LOWER(?) ESCAPE '\\') ORDER BY seen DESC LIMIT ?";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, pattern);
            statement.setString(3, pattern);
            statement.setInt(4, limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<UserMatch> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new UserMatch(rows.getString(1), rows.getString(2),
                            rows.getLong(3), rows.getLong(4)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to search A4Stats users", ex);
        }
    }

    void recordMonologue(String channel, P10User user) {
        execute("UPDATE jserv_a4stats_users SET monologues = monologues + 1 "
                        + "WHERE channel_key = ? AND identity_key = ?",
                statement -> {
                    statement.setString(1, key(channel));
                    statement.setString(2, identityKey(user));
                }, "Unable to update A4Stats consecutive-message count");
    }

    record Totals(
            long users, long lines, long chars, long words, long actions,
            long happy, long sad, long caps, long highlights, long slaps, long slapped,
            long questions, long yelling, long foul, long monologues,
            long ops, long deops, long kicks, long kicked) {
    }

    record UserStats(
            String account, String nick, long firstSeen, long seen, long rating, long lines, long chars, long words,
            long actions, long happy, long sad, long caps, long highlights, long slaps, long slapped,
            long ops, long deops, long questions, long yelling, long foul, long monologues,
            long lastActivity, String lastMessage, String quote) {
    }

    record UserMatch(String account, String nick, long seen, long lines) {
    }

    record Topic(long timestamp, String setBy, String topic) {
    }

    record Kick(long timestamp, String kicker, String victim, String reason) {
    }

    record Relation(String first, String second, long score) {
    }

    private final Database database;

    A4StatsStore(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_a4stats_channels ("
                    + "channel_key VARCHAR(64) PRIMARY KEY, name VARCHAR(64) NOT NULL, "
                    + "active INTEGER NOT NULL, privacy INTEGER NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_a4stats_users ("
                    + "channel_key VARCHAR(64) NOT NULL, identity_key VARCHAR(128) NOT NULL, "
                    + "account_name VARCHAR(128) NOT NULL, account_id BIGINT NOT NULL, "
                    + "current_nick VARCHAR(64) NOT NULL, first_seen BIGINT NOT NULL, seen BIGINT NOT NULL, "
                    + "lines BIGINT NOT NULL, chars BIGINT NOT NULL, words BIGINT NOT NULL, "
                    + "actions BIGINT NOT NULL, happy BIGINT NOT NULL DEFAULT 0, sad BIGINT NOT NULL DEFAULT 0, "
                    + "caps BIGINT NOT NULL DEFAULT 0, highlights BIGINT NOT NULL DEFAULT 0, "
                    + "slaps BIGINT NOT NULL DEFAULT 0, slapped BIGINT NOT NULL DEFAULT 0, "
                    + "rating BIGINT NOT NULL DEFAULT 0, questions BIGINT NOT NULL, yelling BIGINT NOT NULL, "
                    + "foul BIGINT NOT NULL DEFAULT 0, monologues BIGINT NOT NULL DEFAULT 0, "
                    + "ops BIGINT NOT NULL, deops BIGINT NOT NULL, kicks BIGINT NOT NULL, kicked BIGINT NOT NULL, "
                    + "last_activity BIGINT NOT NULL, last_message VARCHAR(512) NOT NULL, quote VARCHAR(512) NOT NULL, "
                    + "PRIMARY KEY (channel_key, identity_key))");
            ensureColumn(connection, "jserv_a4stats_users", "happy", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "sad", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "caps", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "highlights", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "slaps", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "slapped", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "rating", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "foul", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_a4stats_users", "monologues", "BIGINT NOT NULL DEFAULT 0");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_a4stats_users_top "
                    + "ON jserv_a4stats_users (channel_key, lines)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_a4stats_hours ("
                    + "channel_key VARCHAR(64) NOT NULL, identity_key VARCHAR(128) NOT NULL, "
                    + "hour INTEGER NOT NULL, lines BIGINT NOT NULL, "
                    + "PRIMARY KEY (channel_key, identity_key, hour))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_a4stats_topics ("
                    + "id " + database.autoIncrementKey() + ", channel_key VARCHAR(64) NOT NULL, "
                    + "timestamp BIGINT NOT NULL, set_by VARCHAR(128) NOT NULL, topic VARCHAR(512) NOT NULL)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_a4stats_topics_recent "
                    + "ON jserv_a4stats_topics (channel_key, timestamp)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_a4stats_kicks ("
                    + "id " + database.autoIncrementKey() + ", channel_key VARCHAR(64) NOT NULL, "
                    + "timestamp BIGINT NOT NULL, kicker VARCHAR(128) NOT NULL, "
                    + "victim VARCHAR(128) NOT NULL, reason VARCHAR(256) NOT NULL)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_a4stats_kicks_recent "
                    + "ON jserv_a4stats_kicks (channel_key, timestamp)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_a4stats_relations ("
                    + "channel_key VARCHAR(64) NOT NULL, first_key VARCHAR(128) NOT NULL, "
                    + "first_name VARCHAR(128) NOT NULL, second_key VARCHAR(128) NOT NULL, "
                    + "second_name VARCHAR(128) NOT NULL, score BIGINT NOT NULL, last_seen BIGINT NOT NULL, "
                    + "PRIMARY KEY (channel_key, first_key, second_key))");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_a4stats_relations_top "
                    + "ON jserv_a4stats_relations (channel_key, score)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize A4Stats storage", ex);
        }
    }

    Optional<Channel> channel(String name) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT name, privacy FROM jserv_a4stats_channels "
                             + "WHERE channel_key = ? AND active = 1")) {
            statement.setString(1, key(name));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(new Channel(rows.getString(1), rows.getInt(2)))
                        : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to look up A4Stats channel", ex);
        }
    }

    List<Channel> activeChannels() {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT name, privacy FROM jserv_a4stats_channels WHERE active = 1 ORDER BY name");
             ResultSet rows = statement.executeQuery()) {
            List<Channel> channels = new ArrayList<>();
            while (rows.next()) {
                channels.add(new Channel(rows.getString(1), rows.getInt(2)));
            }
            return List.copyOf(channels);
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats channels", ex);
        }
    }

    void enableChannel(String name, int privacy) {
        execute("INSERT INTO jserv_a4stats_channels (channel_key, name, active, privacy) VALUES (?, ?, 1, ?) "
                + "ON CONFLICT (channel_key) DO UPDATE SET name = EXCLUDED.name, "
                + "active = 1, privacy = EXCLUDED.privacy",
                statement -> {
                    statement.setString(1, key(name));
                    statement.setString(2, name);
                    statement.setInt(3, privacy);
                }, "Unable to enable A4Stats channel");
    }

    void disableChannel(String name) {
        execute("UPDATE jserv_a4stats_channels SET active = 0 WHERE channel_key = ?",
                statement -> statement.setString(1, key(name)), "Unable to disable A4Stats channel");
    }

    void setPrivacy(String name, int privacy) {
        execute("UPDATE jserv_a4stats_channels SET privacy = ? WHERE channel_key = ? AND active = 1",
                statement -> {
                    statement.setInt(1, privacy);
                    statement.setString(2, key(name));
                }, "Unable to update A4Stats privacy");
    }

    void recordMessage(
            String channel, P10User user, long now, int hour, int chars, int words,
            boolean action, boolean question, boolean yelling, boolean happy, boolean sad,
            int caps, int highlights, int slaps, int foul, long rating, String lastMessage, String quote) {
        recordUser(channel, user, now, now, 1, chars, words, action ? 1 : 0,
                happy ? 1 : 0, sad ? 1 : 0, caps, highlights, slaps, 0, rating,
                question ? 1 : 0, yelling ? 1 : 0, foul, 0, 0, 0, 0, lastMessage, quote);
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO jserv_a4stats_hours (channel_key, identity_key, hour, lines) "
                            + "VALUES (?, ?, ?, 1) ON CONFLICT (channel_key, identity_key, hour) "
                            + "DO UPDATE SET lines = jserv_a4stats_hours.lines + 1")) {
                statement.setString(1, key(channel));
                statement.setString(2, identityKey(user));
                statement.setInt(3, hour);
                statement.executeUpdate();
                connection.commit();
            } catch (SQLException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update A4Stats hourly counts", ex);
        }
    }

    void recordActivity(String channel, P10User user, long now, String activity, int ops, int deops,
            int kicks, int kicked) {
        recordUser(channel, user, now, now,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0L, 0, 0, 0,
                ops, deops, kicks, kicked, activity, "");
    }

    void recordMention(String channel, P10User user, long now, int highlights, int slapped) {
        String sql = "INSERT INTO jserv_a4stats_users (channel_key, identity_key, account_name, account_id, "
                + "current_nick, first_seen, seen, rating, lines, chars, words, actions, happy, sad, caps, "
                + "highlights, slaps, slapped, questions, yelling, foul, ops, deops, kicks, kicked, "
                + "last_activity, last_message, quote) "
                + "VALUES (?, ?, ?, ?, ?, ?, 0, 0, 0, 0, 0, 0, 0, 0, 0, ?, 0, ?, 0, 0, 0, 0, 0, 0, 0, 0, '', '') "
                + "ON CONFLICT (channel_key, identity_key) DO UPDATE SET "
                + "account_name = EXCLUDED.account_name, account_id = EXCLUDED.account_id, "
                + "current_nick = EXCLUDED.current_nick, "
                + "highlights = jserv_a4stats_users.highlights + EXCLUDED.highlights, "
                + "slapped = jserv_a4stats_users.slapped + EXCLUDED.slapped";
        execute(sql, statement -> {
            statement.setString(1, key(channel));
            statement.setString(2, identityKey(user));
            statement.setString(3, clean(user.accountName(), 128));
            statement.setLong(4, user.accountId());
            statement.setString(5, clean(user.nick(), 64));
            statement.setLong(6, now);
            statement.setInt(7, highlights);
            statement.setInt(8, slapped);
        }, "Unable to update A4Stats mention totals");
    }

    void recordTopic(String channel, P10User setter, long now, String topic) {
        recordActivity(channel, setter, now, "TOPIC " + topic, 0, 0, 0, 0);
        execute("INSERT INTO jserv_a4stats_topics (channel_key, timestamp, set_by, topic) VALUES (?, ?, ?, ?)",
                statement -> {
                    statement.setString(1, key(channel));
                    statement.setLong(2, now);
                    statement.setString(3, displayIdentity(setter));
                    statement.setString(4, clean(topic, 512));
                }, "Unable to record A4Stats topic");
        trimHistory("jserv_a4stats_topics", channel);
    }

    void recordKick(String channel, P10User kicker, P10User victim, long now, String reason) {
        recordActivity(channel, kicker, now, "KICK " + victim.nick() + " " + reason, 0, 0, 1, 0);
        recordActivity(channel, victim, now, "KICKED " + kicker.nick() + " " + reason, 0, 0, 0, 1);
        execute("INSERT INTO jserv_a4stats_kicks (channel_key, timestamp, kicker, victim, reason) "
                        + "VALUES (?, ?, ?, ?, ?)",
                statement -> {
                    statement.setString(1, key(channel));
                    statement.setLong(2, now);
                    statement.setString(3, displayIdentity(kicker));
                    statement.setString(4, displayIdentity(victim));
                    statement.setString(5, clean(reason, 256));
                }, "Unable to record A4Stats kick");
        trimHistory("jserv_a4stats_kicks", channel);
    }

    void recordRelation(String channel, P10User first, P10User second, long now) {
        String firstKey = identityKey(first);
        String secondKey = identityKey(second);
        P10User lower = firstKey.compareTo(secondKey) <= 0 ? first : second;
        P10User higher = lower == first ? second : first;
        execute("INSERT INTO jserv_a4stats_relations "
                        + "(channel_key, first_key, first_name, second_key, second_name, score, last_seen) "
                        + "VALUES (?, ?, ?, ?, ?, 1, ?) ON CONFLICT (channel_key, first_key, second_key) "
                        + "DO UPDATE SET first_name = EXCLUDED.first_name, second_name = EXCLUDED.second_name, "
                        + "score = jserv_a4stats_relations.score + 1, last_seen = EXCLUDED.last_seen",
                statement -> {
                    statement.setString(1, key(channel));
                    statement.setString(2, identityKey(lower));
                    statement.setString(3, displayIdentity(lower));
                    statement.setString(4, identityKey(higher));
                    statement.setString(5, displayIdentity(higher));
                    statement.setLong(6, now);
                }, "Unable to update A4Stats relations");
    }

    List<Relation> relations(String channel, String selector, int limit) {
        String sql = "SELECT first_name, second_name, score FROM jserv_a4stats_relations "
                + "WHERE channel_key = ? AND (LOWER(first_name) = LOWER(?) "
                + "OR LOWER(second_name) = LOWER(?)) ORDER BY score DESC, last_seen DESC LIMIT ?";
        if (selector == null) {
            sql = "SELECT first_name, second_name, score FROM jserv_a4stats_relations "
                    + "WHERE channel_key = ? ORDER BY score DESC, last_seen DESC LIMIT ?";
        }
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            if (selector == null) {
                statement.setInt(2, limit);
            } else {
                statement.setString(2, selector);
                statement.setString(3, selector);
                statement.setInt(4, limit);
            }
            try (ResultSet rows = statement.executeQuery()) {
                List<Relation> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new Relation(rows.getString(1), rows.getString(2), rows.getLong(3)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats relations", ex);
        }
    }

    Totals totals(String channel) {
        String sql = "SELECT COUNT(*), COALESCE(SUM(lines), 0), COALESCE(SUM(chars), 0), "
                + "COALESCE(SUM(words), 0), COALESCE(SUM(actions), 0), "
                + "COALESCE(SUM(happy), 0), COALESCE(SUM(sad), 0), COALESCE(SUM(caps), 0), "
                + "COALESCE(SUM(highlights), 0), COALESCE(SUM(slaps), 0), COALESCE(SUM(slapped), 0), "
                + "COALESCE(SUM(questions), 0), COALESCE(SUM(yelling), 0), "
                + "COALESCE(SUM(foul), 0), COALESCE(SUM(monologues), 0), "
                + "COALESCE(SUM(ops), 0), COALESCE(SUM(deops), 0), "
                + "COALESCE(SUM(kicks), 0), COALESCE(SUM(kicked), 0) "
                + "FROM jserv_a4stats_users WHERE channel_key = ?";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return new Totals(rows.getLong(1), rows.getLong(2), rows.getLong(3),
                        rows.getLong(4), rows.getLong(5), rows.getLong(6), rows.getLong(7),
                        rows.getLong(8), rows.getLong(9), rows.getLong(10), rows.getLong(11),
                        rows.getLong(12), rows.getLong(13), rows.getLong(14), rows.getLong(15),
                        rows.getLong(16), rows.getLong(17), rows.getLong(18), rows.getLong(19));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats totals", ex);
        }
    }

    List<UserStats> topUsers(String channel, int limit) {
        String sql = "SELECT account_name, current_nick, first_seen, seen, rating, lines, chars, words, "
                + "actions, happy, sad, caps, highlights, slaps, slapped, ops, deops, questions, yelling, "
                + "foul, monologues, last_activity, last_message, quote "
                + "FROM jserv_a4stats_users "
                + "WHERE channel_key = ? ORDER BY lines DESC, seen DESC LIMIT ?";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setInt(2, limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<UserStats> users = new ArrayList<>();
                while (rows.next()) {
                    users.add(readUser(rows));
                }
                return List.copyOf(users);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats user rankings", ex);
        }
    }

    List<Long> hourlyTotals(String channel) {
        List<Long> totals = new ArrayList<>(java.util.Collections.nCopies(24, 0L));
        String sql = "SELECT hour, COALESCE(SUM(lines), 0) FROM jserv_a4stats_hours "
                + "WHERE channel_key = ? GROUP BY hour";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    totals.set(rows.getInt(1), rows.getLong(2));
                }
                return List.copyOf(totals);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats hourly counts", ex);
        }
    }

    List<Long> hourlyUserTotals(String channel, String selector) {
        List<Long> totals = new ArrayList<>(java.util.Collections.nCopies(24, 0L));
        String sql = "SELECT h.hour, SUM(h.lines) FROM jserv_a4stats_hours h "
                + "WHERE h.channel_key = ? AND h.identity_key = ("
                + "SELECT identity_key FROM jserv_a4stats_users WHERE channel_key = ? "
                + "AND (LOWER(account_name) = LOWER(?) OR LOWER(current_nick) = LOWER(?)) "
                + "ORDER BY lines DESC LIMIT 1) GROUP BY h.hour";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, key(channel));
            statement.setString(3, selector);
            statement.setString(4, selector);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    totals.set(rows.getInt(1), rows.getLong(2));
                }
                return List.copyOf(totals);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats user hourly counts", ex);
        }
    }

    Optional<UserStats> user(String channel, String selector) {
        String sql = "SELECT account_name, current_nick, first_seen, seen, rating, lines, chars, words, "
                + "actions, happy, sad, caps, highlights, slaps, slapped, ops, deops, questions, yelling, "
                + "foul, monologues, last_activity, last_message, quote "
                + "FROM jserv_a4stats_users "
                + "WHERE channel_key = ? AND (LOWER(account_name) = LOWER(?) OR LOWER(current_nick) = LOWER(?)) "
                + "ORDER BY lines DESC LIMIT 1";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, selector);
            statement.setString(3, selector);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readUser(rows)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to look up A4Stats user", ex);
        }
    }

    long previousSeen(String channel, P10User user) {
        String sql = "SELECT seen FROM jserv_a4stats_users WHERE channel_key = ? AND identity_key = ?";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, identityKey(user));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats user activity time", ex);
        }
    }

    List<Topic> topics(String channel, int limit) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT timestamp, set_by, topic FROM jserv_a4stats_topics "
                             + "WHERE channel_key = ? ORDER BY id DESC LIMIT ?")) {
            statement.setString(1, key(channel));
            statement.setInt(2, limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<Topic> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new Topic(rows.getLong(1), rows.getString(2), rows.getString(3)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats topics", ex);
        }
    }

    List<Kick> kicks(String channel, int limit) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT timestamp, kicker, victim, reason FROM jserv_a4stats_kicks "
                             + "WHERE channel_key = ? ORDER BY id DESC LIMIT ?")) {
            statement.setString(1, key(channel));
            statement.setInt(2, limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<Kick> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new Kick(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4)));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read A4Stats kicks", ex);
        }
    }

    private void recordUser(
            String channel, P10User user, long now, long firstSeen, int lines, int chars, int words,
            int actions, int happy, int sad, int caps, int highlights, int slaps, int slapped,
            long rating, int questions, int yelling, int foul, int ops, int deops, int kicks, int kicked,
            String activity, String quote) {
        String sql = "INSERT INTO jserv_a4stats_users (channel_key, identity_key, account_name, account_id, "
                + "current_nick, first_seen, seen, lines, chars, words, actions, happy, sad, caps, "
                + "highlights, slaps, slapped, rating, questions, yelling, foul, ops, "
                + "deops, kicks, kicked, last_activity, last_message, quote) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (channel_key, identity_key) DO UPDATE SET "
                + "account_name = EXCLUDED.account_name, account_id = EXCLUDED.account_id, "
                + "current_nick = EXCLUDED.current_nick, seen = EXCLUDED.seen, "
                + "lines = jserv_a4stats_users.lines + EXCLUDED.lines, "
                + "chars = jserv_a4stats_users.chars + EXCLUDED.chars, "
                + "words = jserv_a4stats_users.words + EXCLUDED.words, "
                + "actions = jserv_a4stats_users.actions + EXCLUDED.actions, "
                + "happy = jserv_a4stats_users.happy + EXCLUDED.happy, "
                + "sad = jserv_a4stats_users.sad + EXCLUDED.sad, "
                + "caps = jserv_a4stats_users.caps + EXCLUDED.caps, "
                + "highlights = jserv_a4stats_users.highlights + EXCLUDED.highlights, "
                + "slaps = jserv_a4stats_users.slaps + EXCLUDED.slaps, "
                + "slapped = jserv_a4stats_users.slapped + EXCLUDED.slapped, "
                + "rating = jserv_a4stats_users.rating + EXCLUDED.rating, "
                + "questions = jserv_a4stats_users.questions + EXCLUDED.questions, "
                + "yelling = jserv_a4stats_users.yelling + EXCLUDED.yelling, "
                + "foul = jserv_a4stats_users.foul + EXCLUDED.foul, "
                + "ops = jserv_a4stats_users.ops + EXCLUDED.ops, "
                + "deops = jserv_a4stats_users.deops + EXCLUDED.deops, "
                + "kicks = jserv_a4stats_users.kicks + EXCLUDED.kicks, "
                + "kicked = jserv_a4stats_users.kicked + EXCLUDED.kicked, "
                + "last_activity = EXCLUDED.last_activity, last_message = EXCLUDED.last_message, "
                + "quote = CASE WHEN EXCLUDED.quote <> '' THEN EXCLUDED.quote "
                + "ELSE jserv_a4stats_users.quote END";
        execute(sql, statement -> {
            statement.setString(1, key(channel));
            statement.setString(2, identityKey(user));
            statement.setString(3, clean(user.accountName(), 128));
            statement.setLong(4, user.accountId());
            statement.setString(5, clean(user.nick(), 64));
            statement.setLong(6, firstSeen);
            statement.setLong(7, now);
            statement.setInt(8, lines);
            statement.setInt(9, chars);
            statement.setInt(10, words);
            statement.setInt(11, actions);
            statement.setInt(12, happy);
            statement.setInt(13, sad);
            statement.setInt(14, caps);
            statement.setInt(15, highlights);
            statement.setInt(16, slaps);
            statement.setInt(17, slapped);
            statement.setLong(18, rating);
            statement.setInt(19, questions);
            statement.setInt(20, yelling);
            statement.setInt(21, foul);
            statement.setInt(22, ops);
            statement.setInt(23, deops);
            statement.setInt(24, kicks);
            statement.setInt(25, kicked);
            statement.setLong(26, now);
            statement.setString(27, clean(activity, 512));
            statement.setString(28, clean(quote, 512));
        }, "Unable to update A4Stats user totals");
    }

    private void execute(String sql, Binder binder, String error) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException(error, ex);
        }
    }

    private void trimHistory(String table, String channel) {
        if (!table.equals("jserv_a4stats_topics") && !table.equals("jserv_a4stats_kicks")) {
            throw new IllegalArgumentException("Unsupported A4Stats history table");
        }
        String sql = "DELETE FROM " + table + " WHERE channel_key = ? AND id NOT IN "
                + "(SELECT id FROM " + table + " WHERE channel_key = ? ORDER BY id DESC LIMIT 10)";
        execute(sql, statement -> {
            statement.setString(1, key(channel));
            statement.setString(2, key(channel));
        }, "Unable to trim A4Stats event history");
    }

    private static UserStats readUser(ResultSet rows) throws SQLException {
        return new UserStats(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getLong(4),
                rows.getLong(5), rows.getLong(6), rows.getLong(7), rows.getLong(8),
                rows.getLong(9), rows.getLong(10), rows.getLong(11), rows.getLong(12),
                rows.getLong(13), rows.getLong(14), rows.getLong(15), rows.getLong(16),
                rows.getLong(17), rows.getLong(18), rows.getLong(19), rows.getLong(20),
                rows.getLong(21), rows.getLong(22), rows.getString(23), rows.getString(24));
    }

    private static void ensureColumn(Connection connection, String table, String column, String definition)
            throws SQLException {
        boolean exists = false;
        try (ResultSet columns = connection.getMetaData().getColumns(null, null, table, column)) {
            exists = columns.next();
        }
        if (!exists) {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            }
        }
    }

    static String identityKey(P10User user) {
        if (user.accountId() > 0) {
            return "id:" + user.accountId();
        }
        if (!user.accountName().isBlank()) {
            return "account:" + key(user.accountName());
        }
        return "session:" + user.numeric() + ":" + user.signonTimestamp();
    }

    private static String displayIdentity(P10User user) {
        return user.accountName().isBlank() ? clean(user.nick(), 128) : clean(user.accountName(), 128);
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static String clean(String value, int maximumLength) {
        String cleaned = value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").trim();
        return cleaned.substring(0, Math.min(cleaned.length(), maximumLength));
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }
}
