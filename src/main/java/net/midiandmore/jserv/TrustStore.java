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

final class TrustStore {
    static final int ENFORCE_IDENT = 1;
    static final int NO_CLEANUP = 2;
    static final int PROTECTED = 4;
    static final int RELIABLE_USERNAME = 8;
    static final int UNTHROTTLE = 16;

    record Group(
            int id, String name, int trustedFor, int flags, int maxPerIdent, int maxUsage,
            long expires, long lastSeen, long lastMaxUserReset, String createdBy,
            String contact, String comment) {
    }

    record Host(
            int id, int groupId, TrustCidr cidr, int maxUsage, long lastSeen, long created,
            int maxPerNode, int nodeBits) {
    }

    private final Database database;

    TrustStore(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trust_groups ("
                    + "id " + database.autoIncrementKey() + ", name VARCHAR(100) NOT NULL UNIQUE, "
                    + "trusted_for INTEGER NOT NULL, flags INTEGER NOT NULL, max_per_ident INTEGER NOT NULL, "
                    + "max_usage INTEGER NOT NULL, expires BIGINT NOT NULL, last_seen BIGINT NOT NULL, "
                    + "last_max_user_reset BIGINT NOT NULL, created_by VARCHAR(100) NOT NULL, "
                    + "contact VARCHAR(100) NOT NULL, comment VARCHAR(300) NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trust_hosts ("
                    + "id " + database.autoIncrementKey() + ", group_id INTEGER NOT NULL, cidr VARCHAR(64) NOT NULL UNIQUE, "
                    + "max_usage INTEGER NOT NULL, last_seen BIGINT NOT NULL, created BIGINT NOT NULL, "
                    + "max_per_node INTEGER NOT NULL, node_bits INTEGER NOT NULL, "
                    + "FOREIGN KEY(group_id) REFERENCES jserv_trust_groups(id))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_trust_log ("
                    + "id " + database.autoIncrementKey() + ", group_id INTEGER NOT NULL, "
                    + "group_name VARCHAR(100) NOT NULL, created BIGINT NOT NULL, actor VARCHAR(100) NOT NULL, "
                    + "message VARCHAR(200) NOT NULL)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to initialize Newserv-compatible Trusts storage", ex);
        }
    }

    List<Group> groups() {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id, name, trusted_for, flags, max_per_ident, max_usage, expires, last_seen, "
                             + "last_max_user_reset, created_by, contact, comment "
                             + "FROM jserv_trust_groups ORDER BY id");
             ResultSet rows = statement.executeQuery()) {
            List<Group> result = new ArrayList<>();
            while (rows.next()) {
                result.add(readGroup(rows));
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read Trusts groups", ex);
        }
    }

    List<Host> hosts() {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id, group_id, cidr, max_usage, last_seen, created, max_per_node, node_bits "
                             + "FROM jserv_trust_hosts ORDER BY id");
             ResultSet rows = statement.executeQuery()) {
            List<Host> result = new ArrayList<>();
            while (rows.next()) {
                result.add(readHost(rows));
            }
            return List.copyOf(result);
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read Trusts hosts", ex);
        }
    }

    Optional<Group> group(String selector) {
        String normalized = selector.toLowerCase(Locale.ROOT);
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     normalized.matches("#?\\d+")
                             ? "SELECT id, name, trusted_for, flags, max_per_ident, max_usage, expires, "
                                     + "last_seen, last_max_user_reset, created_by, contact, comment "
                                     + "FROM jserv_trust_groups WHERE id = ?"
                             : "SELECT id, name, trusted_for, flags, max_per_ident, max_usage, expires, "
                                     + "last_seen, last_max_user_reset, created_by, contact, comment "
                                     + "FROM jserv_trust_groups WHERE LOWER(name) = ?")) {
            if (normalized.matches("#?\\d+")) {
                statement.setInt(1, Integer.parseInt(normalized.replace("#", "")));
            } else {
                statement.setString(1, normalized);
            }
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readGroup(rows)) : Optional.empty();
            }
        } catch (SQLException | NumberFormatException ex) {
            throw new IllegalStateException("Unable to look up Trusts group", ex);
        }
    }

    Optional<Host> host(String cidr) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id, group_id, cidr, max_usage, last_seen, created, max_per_node, node_bits "
                             + "FROM jserv_trust_hosts WHERE cidr = ?")) {
            statement.setString(1, cidr);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(readHost(rows)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to look up Trusts host", ex);
        }
    }

    Optional<TrustStore.Host> match(String address) {
        return match(address, hosts());
    }

    Optional<TrustStore.Host> match(String address, List<TrustStore.Host> candidates) {
        return candidates.stream().filter(host -> host.cidr().contains(address))
                .max((first, second) -> Integer.compare(first.cidr().prefixLength(),
                        second.cidr().prefixLength()));
    }

    int addGroup(String name, int trustedFor, int maxPerIdent, int flags,
            String createdBy, String contact, String comment) {
        String sql = "INSERT INTO jserv_trust_groups "
                + "(name, trusted_for, flags, max_per_ident, max_usage, expires, last_seen, "
                + "last_max_user_reset, created_by, contact, comment) VALUES (?, ?, ?, ?, 0, 0, 0, 0, ?, ?, ?)";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, name);
            statement.setInt(2, trustedFor);
            statement.setInt(3, flags);
            statement.setInt(4, maxPerIdent);
            statement.setString(5, createdBy);
            statement.setString(6, contact);
            statement.setString(7, comment);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Database did not return the new Trusts group ID");
                }
                return keys.getInt(1);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to create Trusts group", ex);
        }
    }

    int addHost(int groupId, TrustCidr cidr, int maxPerNode, int nodeBits, long now) {
        String sql = "INSERT INTO jserv_trust_hosts "
                + "(group_id, cidr, max_usage, last_seen, created, max_per_node, node_bits) "
                + "VALUES (?, ?, 0, 0, ?, ?, ?)";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setInt(1, groupId);
            statement.setString(2, cidr.display());
            statement.setLong(3, now);
            statement.setInt(4, maxPerNode);
            statement.setInt(5, nodeBits);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Database did not return the new Trusts host ID");
                }
                return keys.getInt(1);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to add Trusts host", ex);
        }
    }

    void updateGroup(Group group) {
        String sql = "UPDATE jserv_trust_groups SET name = ?, trusted_for = ?, flags = ?, "
                + "max_per_ident = ?, max_usage = ?, expires = ?, last_seen = ?, "
                + "last_max_user_reset = ?, created_by = ?, contact = ?, comment = ? WHERE id = ?";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, group.name());
            statement.setInt(2, group.trustedFor());
            statement.setInt(3, group.flags());
            statement.setInt(4, group.maxPerIdent());
            statement.setInt(5, group.maxUsage());
            statement.setLong(6, group.expires());
            statement.setLong(7, group.lastSeen());
            statement.setLong(8, group.lastMaxUserReset());
            statement.setString(9, group.createdBy());
            statement.setString(10, group.contact());
            statement.setString(11, group.comment());
            statement.setInt(12, group.id());
            requireUpdated(statement.executeUpdate(), "Trusts group does not exist");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update Trusts group", ex);
        }
    }

    void updateHost(Host host) {
        String sql = "UPDATE jserv_trust_hosts SET group_id = ?, cidr = ?, max_usage = ?, last_seen = ?, "
                + "created = ?, max_per_node = ?, node_bits = ? WHERE id = ?";
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, host.groupId());
            statement.setString(2, host.cidr().display());
            statement.setInt(3, host.maxUsage());
            statement.setLong(4, host.lastSeen());
            statement.setLong(5, host.created());
            statement.setInt(6, host.maxPerNode());
            statement.setInt(7, host.nodeBits());
            statement.setInt(8, host.id());
            requireUpdated(statement.executeUpdate(), "Trusts host does not exist");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update Trusts host", ex);
        }
    }

    void deleteHost(int id) {
        execute("DELETE FROM jserv_trust_hosts WHERE id = ?", id, "Unable to delete Trusts host");
    }

    void deleteGroup(int id) {
        execute("DELETE FROM jserv_trust_groups WHERE id = ?", id, "Unable to delete Trusts group");
    }

    void deleteHostsForGroup(int groupId) {
        execute("DELETE FROM jserv_trust_hosts WHERE group_id = ?", groupId,
                "Unable to delete Trusts hosts");
    }

    void recordUsage(Group group, Host host, int groupCount, int hostCount, long now) {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (PreparedStatement updateHost = connection.prepareStatement(
                    "UPDATE jserv_trust_hosts SET last_seen = ?, max_usage = ? WHERE id = ?");
                 PreparedStatement updateGroup = connection.prepareStatement(
                         "UPDATE jserv_trust_groups SET last_seen = ?, max_usage = ? WHERE id = ?")) {
                updateHost.setLong(1, now);
                updateHost.setInt(2, Math.max(host.maxUsage(), hostCount));
                updateHost.setInt(3, host.id());
                updateHost.executeUpdate();
                updateGroup.setLong(1, now);
                updateGroup.setInt(2, Math.max(group.maxUsage(), groupCount));
                updateGroup.setInt(3, group.id());
                updateGroup.executeUpdate();
                connection.commit();
            } catch (SQLException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update Trusts usage", ex);
        }
    }

    void addLog(Group group, String actor, String message, long now) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO jserv_trust_log (group_id, group_name, created, actor, message) "
                             + "VALUES (?, ?, ?, ?, ?)")) {
            statement.setInt(1, group.id());
            statement.setString(2, group.name());
            statement.setLong(3, now);
            statement.setString(4, actor);
            statement.setString(5, message);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to log Trusts change", ex);
        }
    }

    List<String> logs(int groupId, int limit) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT created, actor, message FROM jserv_trust_log "
                             + "WHERE group_id = ? ORDER BY id DESC")) {
            statement.setInt(1, groupId);
            statement.setMaxRows(limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<String> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(rows.getLong(1) + " " + rows.getString(2) + " " + rows.getString(3));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read Trusts log", ex);
        }
    }

    List<String> logsMatching(String pattern, int limit) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT created, group_id, group_name, actor, message FROM jserv_trust_log "
                             + "WHERE LOWER(message) LIKE LOWER(?) ORDER BY created DESC")) {
            statement.setString(1, "%" + pattern + "%");
            statement.setMaxRows(limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<String> result = new ArrayList<>();
                while (rows.next()) {
                    result.add("[" + rows.getLong(1) + "] #" + rows.getInt(2) + "/"
                            + rows.getString(3) + " (" + rows.getString(4) + ") " + rows.getString(5));
                }
                return List.copyOf(result);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to search Trusts log", ex);
        }
    }

    void upsertGroup(Group group) {
        String sql = "INSERT INTO jserv_trust_groups (id, name, trusted_for, flags, max_per_ident, max_usage, "
                + "expires, last_seen, last_max_user_reset, created_by, contact, comment) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, trusted_for = EXCLUDED.trusted_for, "
                + "flags = EXCLUDED.flags, max_per_ident = EXCLUDED.max_per_ident, max_usage = EXCLUDED.max_usage, "
                + "expires = EXCLUDED.expires, last_seen = EXCLUDED.last_seen, "
                + "last_max_user_reset = EXCLUDED.last_max_user_reset, created_by = EXCLUDED.created_by, "
                + "contact = EXCLUDED.contact, comment = EXCLUDED.comment";
        executeUpsert(sql, statement -> bindGroup(statement, group));
    }

    void upsertHost(Host host) {
        String sql = "INSERT INTO jserv_trust_hosts (id, group_id, cidr, max_usage, last_seen, created, "
                + "max_per_node, node_bits) VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (id) DO UPDATE SET group_id = EXCLUDED.group_id, cidr = EXCLUDED.cidr, "
                + "max_usage = EXCLUDED.max_usage, last_seen = EXCLUDED.last_seen, created = EXCLUDED.created, "
                + "max_per_node = EXCLUDED.max_per_node, node_bits = EXCLUDED.node_bits";
        executeUpsert(sql, statement -> bindHost(statement, host));
    }

    void replaceSnapshot(List<Group> groups, List<Host> hosts) {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (Statement delete = connection.createStatement()) {
                delete.executeUpdate("DELETE FROM jserv_trust_hosts");
                delete.executeUpdate("DELETE FROM jserv_trust_groups");
            }
            try (PreparedStatement insertGroup = connection.prepareStatement(
                    "INSERT INTO jserv_trust_groups (id, name, trusted_for, flags, max_per_ident, max_usage, "
                            + "expires, last_seen, last_max_user_reset, created_by, contact, comment) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                 PreparedStatement insertHost = connection.prepareStatement(
                         "INSERT INTO jserv_trust_hosts (id, group_id, cidr, max_usage, last_seen, created, "
                                 + "max_per_node, node_bits) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (Group group : groups) {
                    bindGroup(insertGroup, group);
                    insertGroup.addBatch();
                }
                insertGroup.executeBatch();
                for (Host host : hosts) {
                    bindHost(insertHost, host);
                    insertHost.addBatch();
                }
                insertHost.executeBatch();
                if (!database.sqlite()) {
                    try (Statement reset = connection.createStatement()) {
                        reset.executeQuery("SELECT setval(pg_get_serial_sequence('jserv_trust_groups', 'id'), "
                                + "COALESCE(MAX(id), 1), COUNT(*) > 0) FROM jserv_trust_groups").close();
                        reset.executeQuery("SELECT setval(pg_get_serial_sequence('jserv_trust_hosts', 'id'), "
                                + "COALESCE(MAX(id), 1), COUNT(*) > 0) FROM jserv_trust_hosts").close();
                    }
                }
                connection.commit();
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to replace Trusts replication snapshot", ex);
        }
    }

    private void execute(String sql, int id, String error) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, id);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException(error, ex);
        }
    }

    private void executeUpsert(String sql, Binder binder) {
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to replicate Trusts data", ex);
        }
    }

    private static Group readGroup(ResultSet rows) throws SQLException {
        return new Group(rows.getInt(1), rows.getString(2), rows.getInt(3), rows.getInt(4), rows.getInt(5),
                rows.getInt(6), rows.getLong(7), rows.getLong(8), rows.getLong(9),
                rows.getString(10), rows.getString(11), rows.getString(12));
    }

    private static Host readHost(ResultSet rows) throws SQLException {
        String storedCidr = rows.getString(3);
        TrustCidr cidr = TrustCidr.parse(storedCidr)
                .orElseThrow(() -> new SQLException("Invalid stored Trusts CIDR: " + storedCidr));
        return new Host(rows.getInt(1), rows.getInt(2), cidr, rows.getInt(4), rows.getLong(5),
                rows.getLong(6), rows.getInt(7), rows.getInt(8));
    }

    private static void bindGroup(PreparedStatement statement, Group group) throws SQLException {
        statement.setInt(1, group.id());
        statement.setString(2, group.name());
        statement.setInt(3, group.trustedFor());
        statement.setInt(4, group.flags());
        statement.setInt(5, group.maxPerIdent());
        statement.setInt(6, group.maxUsage());
        statement.setLong(7, group.expires());
        statement.setLong(8, group.lastSeen());
        statement.setLong(9, group.lastMaxUserReset());
        statement.setString(10, group.createdBy());
        statement.setString(11, group.contact());
        statement.setString(12, group.comment());
    }

    private static void bindHost(PreparedStatement statement, Host host) throws SQLException {
        statement.setInt(1, host.id());
        statement.setInt(2, host.groupId());
        statement.setString(3, host.cidr().display());
        statement.setInt(4, host.maxUsage());
        statement.setLong(5, host.lastSeen());
        statement.setLong(6, host.created());
        statement.setInt(7, host.maxPerNode());
        statement.setInt(8, host.nodeBits());
    }

    private static void requireUpdated(int count, String message) throws SQLException {
        if (count != 1) {
            throw new SQLException(message);
        }
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }
}
