package net.midiandmore.jserv;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class ChanServStore {
    static final long USER_FLAG_STAFF = 1L << 3;
    static final long USER_FLAG_OPER = 1L << 5;
    static final long USER_FLAG_DEV = 1L << 6;
    static final long USER_FLAG_HELPER = 1L << 8;
    static final long USER_FLAG_ADMIN = 1L << 9;
    static final long CHANLEV_FLAG_VOICE = 1L << 12;
    static final long CHANLEV_FLAG_OP = 1L << 13;
    static final long CHANLEV_FLAG_MASTER = 1L << 14;
    static final long CHANLEV_FLAG_OWNER = 1L << 15;
    static final long CHANLEV_FLAG_HALFOP = 1L << 16;
    private static final long CHANLEV_ROLE_FLAGS = CHANLEV_FLAG_VOICE | CHANLEV_FLAG_HALFOP
            | CHANLEV_FLAG_OP | CHANLEV_FLAG_MASTER | CHANLEV_FLAG_OWNER;
    static final long CHAN_FLAG_JOINED = 1L << 7;
    static final long CHAN_FLAG_ENFORCE = 1L << 3;
    static final long CHAN_FLAG_WELCOME = 1L << 13;
    static final long CHAN_FLAG_SUSPENDED = 1L << 14;
    static final int MAX_CHANNEL_AUTOLIMIT = 32767;
    private static final long CHAN_FLAGS_DEFAULT = CHAN_FLAG_JOINED | CHAN_FLAG_ENFORCE | CHAN_FLAG_WELCOME;
    private static final long LEGACY_CHANLEV_FLAG_HALFOP = 1L << 13;
    private static final long LEGACY_CHANLEV_FLAG_OP = 1L << 14;
    private static final long LEGACY_CHANLEV_FLAG_MASTER = 1L << 15;
    private static final long LEGACY_CHANLEV_FLAG_OWNER = 1L << 16;

    record RegisteredChannel(String name, String founder, long registeredAt, long flags) {
    }

    record ChannelAccessSummary(String channel, String founder, long channelFlags, int accessLevel, long accessFlags) {
    }

    record AccessEntry(String account, int level, long flags) {
    }

    record ChannelBan(String mask, String setBy, String reason, long createdAt, long expiresAt) {
        ChannelBan(String mask, String setBy, String reason, long createdAt) {
            this(mask, setBy, reason, createdAt, 0);
        }
    }

    record ExpiredChannelBan(String channel, ChannelBan ban) {
    }

    record SuspendedChannel(String name, String suspendedBy, String reason, long suspendedAt) {
    }

    record ScramCredentials(byte[] salt, int iterations, byte[] saltedPassword) {
    }

    record VHost(String ident, String host, long changedAt) {
    }

    record ChannelModePolicy(String forcedModes, String deniedModes, String key, Integer limit) {
    }

    private record PasswordHash(String salt, String hash) {
    }

    private record LegacyAccessRow(String channelKey, String usernameKey, long flags) {
    }

    private static final int PASSWORD_ITERATIONS = 310_000;
    private static final int PASSWORD_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final int DEFAULT_CHANNEL_AUTOLIMIT = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Database database;
    private String authBaseUrl;
    private String authSecret;
    private long authTtlSeconds = AuthId.DEFAULT_TTL_SECONDS;

    ChanServStore(Map<String, String> options) {
        this(Database.fromServiceOptions(options));
    }

    ChanServStore(Database database) {
        this.database = database;
        initializeSchema();
    }

    boolean createAccount(String username, String email, String password, long createdAt) {
        PasswordHash hash = hashPassword(password);
        String sql = "INSERT INTO jserv_chanserv_users "
                + "(username_key, username, email, password_salt, password_hash, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)";
        String mailId = java.util.UUID.randomUUID().toString();
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, key(username));
                statement.setString(2, username);
                statement.setString(3, email);
                statement.setString(4, hash.salt());
                statement.setString(5, hash.hash());
                statement.setLong(6, createdAt);
                statement.executeUpdate();
                assignAccountId(connection, key(username));
                saveScram(connection, key(username), password);
                purgeExpiredTokens(connection, createdAt);
                String body = "Account: " + username + "\nPassword: " + password + "\n";
                if (authBaseUrl != null) {
                    String authId = AuthId.generate();
                    try (PreparedStatement inactive = connection.prepareStatement(
                            "UPDATE jserv_chanserv_users SET activated = 0 WHERE username_key = ?")) {
                        inactive.setString(1, key(username));
                        inactive.executeUpdate();
                    }
                    insertAuthId(connection, authId, key(username), createdAt, createdAt + authTtlSeconds);
                    String proof = AuthId.proof(authSecret, accountId(connection, key(username)), authId);
                    body += "\nOpen this link within " + (authTtlSeconds / 60)
                            + " minutes to activate your account (login is not possible before):\n"
                            + AuthId.link(authBaseUrl, authId, proof) + "\n\nKeep this link private.\n";
                }
                insertMail(connection, mailId, email, "ChanServ account created", body, createdAt);
                connection.commit();
                return true;
            } catch (SQLException ex) {
                rollback(connection, ex);
                if (isUniqueViolation(ex) && accountExists(connection, username)) {
                    return false;
                }
                throw ex;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not create ChanServ account", ex);
        }
    }

    boolean authenticate(String username, String password) {
        String sql = "SELECT password_salt, password_hash, activated FROM jserv_chanserv_users "
                + "WHERE username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    hashPassword(password);
                    return false;
                }

                if (!verifyPassword(password, new PasswordHash(
                        result.getString("password_salt"), result.getString("password_hash")))) {
                    return false;
                }
                if (result.getLong("activated") == 0) {
                    return false;
                }
            }
            if (!hasScram(connection, key(username))) {
                saveScram(connection, key(username), password);
            }
            return true;
        } catch (SQLException ex) {
            throw storageFailure("Could not authenticate ChanServ account", ex);
        }
    }

    boolean accountExists(String username) {
        try (Connection connection = openConnection()) {
            return accountExists(connection, username);
        } catch (SQLException ex) {
            throw storageFailure("Could not check ChanServ account", ex);
        }
    }

    Optional<Long> accountCreatedAt(String username) {
        String sql = "SELECT created_at FROM jserv_chanserv_users WHERE username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(result.getLong(1)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ account creation time", ex);
        }
    }

    Optional<String> accountName(String username) {
        String sql = "SELECT username FROM jserv_chanserv_users WHERE username_key = ? AND activated <> 0";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(result.getString(1)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ account", ex);
        }
    }

    long accountId(String username) {
        String sql = "SELECT user_id FROM jserv_chanserv_users WHERE username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ account id", ex);
        }
    }

    private static void assignAccountId(Connection connection, String usernameKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE jserv_chanserv_users SET user_id = "
                        + "(SELECT COALESCE(MAX(user_id), 0) + 1 FROM jserv_chanserv_users) "
                        + "WHERE username_key = ?")) {
            statement.setString(1, usernameKey);
            statement.executeUpdate();
        }
    }

    private static void ensureColumn(
            Connection connection, String table, String column, String definition) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(null, null, table, column)) {
            if (columns.next()) {
                return;
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    private static void migrateAccountIds(Connection connection) throws SQLException {
        ensureColumn(connection, "jserv_chanserv_users", "user_id", "BIGINT");
        ensureColumn(connection, "jserv_chanserv_users", "flags", "BIGINT NOT NULL DEFAULT 0");
        List<String> missing = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT username_key FROM jserv_chanserv_users WHERE user_id IS NULL "
                             + "ORDER BY created_at, username_key")) {
            while (result.next()) {
                missing.add(result.getString(1));
            }
        }
        for (String usernameKey : missing) {
            assignAccountId(connection, usernameKey);
        }
    }

    private static void migrateChanLevRoleFlags(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_migrations (
                      migration_key VARCHAR(100) PRIMARY KEY
                    )
                    """);
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM jserv_chanserv_migrations WHERE migration_key = ?")) {
            statement.setString(1, "chanlev_roles_newserv_bits_v1");
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    return;
                }
            }
        }

        connection.setAutoCommit(false);
        try {
            List<LegacyAccessRow> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery(
                         "SELECT channel_key, username_key, access_flags FROM jserv_chanserv_access")) {
                while (result.next()) {
                    rows.add(new LegacyAccessRow(result.getString(1), result.getString(2), result.getLong(3)));
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE jserv_chanserv_access SET access_flags = ? "
                            + "WHERE channel_key = ? AND username_key = ?")) {
                for (LegacyAccessRow row : rows) {
                    statement.setLong(1, migrateLegacyChanLevFlags(row.flags()));
                    statement.setString(2, row.channelKey());
                    statement.setString(3, row.usernameKey());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO jserv_chanserv_migrations (migration_key) VALUES (?)")) {
                statement.setString(1, "chanlev_roles_newserv_bits_v1");
                statement.executeUpdate();
            }
            connection.commit();
        } catch (SQLException ex) {
            connection.rollback();
            throw ex;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static long migrateLegacyChanLevFlags(long flags) {
        long remapped = flags & ~CHANLEV_ROLE_FLAGS;
        if ((flags & CHANLEV_FLAG_VOICE) != 0) {
            remapped |= CHANLEV_FLAG_VOICE;
        }
        if ((flags & LEGACY_CHANLEV_FLAG_HALFOP) != 0) {
            remapped |= CHANLEV_FLAG_HALFOP;
        }
        if ((flags & LEGACY_CHANLEV_FLAG_OP) != 0) {
            remapped |= CHANLEV_FLAG_OP;
        }
        if ((flags & LEGACY_CHANLEV_FLAG_MASTER) != 0) {
            remapped |= CHANLEV_FLAG_MASTER;
        }
        if ((flags & LEGACY_CHANLEV_FLAG_OWNER) != 0) {
            remapped |= CHANLEV_FLAG_OWNER;
        }
        return remapped;
    }

    long accountFlags(String username) {
        String sql = "SELECT flags FROM jserv_chanserv_users WHERE username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ account flags", ex);
        }
    }

    boolean updateAccountFlags(String username, long flags) {
        String sql = "UPDATE jserv_chanserv_users SET flags = ? WHERE username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, flags);
            statement.setString(2, key(username));
            return statement.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ account flags", ex);
        }
    }

    Optional<ScramCredentials> scramCredentials(String username, String hash) {
        String sql = "SELECT s.salt, s.iterations, s.salted_password FROM jserv_chanserv_scram s "
                + "JOIN jserv_chanserv_users u ON u.username_key = s.username_key "
                + "WHERE s.username_key = ? AND s.hash = ? AND u.activated <> 0";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            statement.setString(2, hash);
            try (ResultSet result = statement.executeQuery()) {
                return result.next()
                        ? Optional.of(new ScramCredentials(Base64.getDecoder().decode(result.getString(1)),
                                result.getInt(2), Base64.getDecoder().decode(result.getString(3))))
                        : Optional.empty();
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read SCRAM credentials", ex);
        }
    }

    private static final String[] SCRAM_HASHES = {"SHA-1", "SHA-256", "SHA-512"};
    private static final int SCRAM_ITERATIONS = 4096;

    private static boolean hasScram(Connection connection, String usernameKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM jserv_chanserv_scram WHERE username_key = ?")) {
            statement.setString(1, usernameKey);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getInt(1) >= SCRAM_HASHES.length;
            }
        }
    }

    /** Stores SASL SCRAM verifiers; they can only be derived while the plaintext password is known. */
    private static void saveScram(Connection connection, String usernameKey, String password) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM jserv_chanserv_scram WHERE username_key = ?")) {
            delete.setString(1, usernameKey);
            delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO jserv_chanserv_scram (username_key, hash, salt, iterations, salted_password) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            for (String hash : SCRAM_HASHES) {
                byte[] salt = new byte[18];
                RANDOM.nextBytes(salt);
                insert.setString(1, usernameKey);
                insert.setString(2, hash);
                insert.setString(3, Base64.getEncoder().encodeToString(salt));
                insert.setInt(4, SCRAM_ITERATIONS);
                insert.setString(5, Base64.getEncoder().encodeToString(
                        Scram.saltedPassword(password, salt, SCRAM_ITERATIONS, hash)));
                insert.executeUpdate();
            }
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Could not derive SCRAM credentials", ex);
        }
    }

    Optional<VHost> vhost(String username) {
        String sql = "SELECT ident, host, changed_at FROM jserv_hostserv_hosts WHERE username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next()
                        ? Optional.of(new VHost(result.getString(1), result.getString(2), result.getLong(3)))
                        : Optional.empty();
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read HostServ virtual host", ex);
        }
    }

    void saveVhost(String username, String ident, String host, long changedAt) {
        try (Connection connection = openConnection()) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE jserv_hostserv_hosts SET ident = ?, host = ?, changed_at = ? WHERE username_key = ?")) {
                update.setString(1, ident);
                update.setString(2, host);
                update.setLong(3, changedAt);
                update.setString(4, key(username));
                if (update.executeUpdate() > 0) {
                    return;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO jserv_hostserv_hosts (username_key, ident, host, changed_at) VALUES (?, ?, ?, ?)")) {
                insert.setString(1, key(username));
                insert.setString(2, ident);
                insert.setString(3, host);
                insert.setLong(4, changedAt);
                insert.executeUpdate();
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not save HostServ virtual host", ex);
        }
    }

    boolean updatePassword(String username, String password, long changedAt) {
        return updatePassword(username, password, changedAt, null, "ChanServ password changed",
                "The password for account " + username + " was changed.");
    }

    /** Mails a single-use confirmation code if the email matches; no password is changed yet. */
    boolean requestPasswordReset(String username, String email, long now, long ttlSeconds) {
        String code = AuthId.generate();
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                String registered;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT email FROM jserv_chanserv_users WHERE username_key = ?")) {
                    query.setString(1, key(username));
                    try (ResultSet result = query.executeQuery()) {
                        if (!result.next()) {
                            return false;
                        }
                        registered = result.getString(1);
                    }
                }
                if (!registered.equalsIgnoreCase(email) || recentMailCount(connection, registered, now) >= MAIL_QUOTA) {
                    return false;
                }
                purgeExpiredTokens(connection, now);
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM jserv_password_resets WHERE username_key = ?")) {
                    delete.setString(1, key(username));
                    delete.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO jserv_password_resets (token_hash, username_key, expires_at) VALUES (?, ?, ?)")) {
                    insert.setString(1, AuthId.hash(code));
                    insert.setString(2, key(username));
                    insert.setLong(3, now + ttlSeconds);
                    insert.executeUpdate();
                }
                insertMail(connection, java.util.UUID.randomUUID().toString(), registered,
                        "ChanServ password reset confirmation",
                        "A temporary password was requested for account " + username + ".\n\n"
                                + "To confirm, send this to the service within " + (ttlSeconds / 60) + " minutes:\n"
                                + "CONFIRMPASSWORD " + username + " " + code + "\n\n"
                                + "If you did not request this, ignore this mail; your password is unchanged.\n",
                        now);
                connection.commit();
                return true;
            } catch (SQLException ex) {
                rollback(connection, ex);
                throw ex;
            } finally {
                if (!connection.getAutoCommit()) {
                    connection.rollback();
                }
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not queue password reset confirmation", ex);
        }
    }

    /** Consumes the confirmation code (single use) and mails a temporary password. */
    boolean confirmPasswordReset(String username, String code, String temporaryPassword, long now) {
        if (!AuthId.wellFormed(code)) {
            return false;
        }
        boolean valid;
        try (Connection connection = openConnection();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_password_resets WHERE token_hash = ? AND username_key = ? "
                             + "AND expires_at > ?")) {
            delete.setString(1, AuthId.hash(code));
            delete.setString(2, key(username));
            delete.setLong(3, now);
            valid = delete.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw storageFailure("Could not verify password reset code", ex);
        }
        return valid && updatePassword(username, temporaryPassword, now, null, "ChanServ temporary password",
                "Account: " + username + "\nTemporary password: " + temporaryPassword
                        + "\n\nLog in manually with AUTH and change it immediately with NEWPASS.\n");
    }

    private boolean updatePassword(String username, String password, long changedAt, String requiredEmail,
            String mailSubject, String mailBody) {
        PasswordHash hash = hashPassword(password);
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                String email;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT email FROM jserv_chanserv_users WHERE username_key = ?")) {
                    query.setString(1, key(username));
                    try (ResultSet result = query.executeQuery()) {
                        if (!result.next()) {
                            connection.rollback();
                            return false;
                        }
                        email = result.getString(1);
                    }
                }
                if (requiredEmail != null && !email.equalsIgnoreCase(requiredEmail)) {
                    connection.rollback();
                    return false;
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE jserv_chanserv_users SET password_salt = ?, password_hash = ? "
                                + "WHERE username_key = ?")) {
                    update.setString(1, hash.salt());
                    update.setString(2, hash.hash());
                    update.setString(3, key(username));
                    if (update.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }
                saveScram(connection, key(username), password);
                deleteTokens(connection, key(username));
                insertMail(connection, java.util.UUID.randomUUID().toString(), email,
                        mailSubject, mailBody, changedAt);
                connection.commit();
                return true;
            } catch (SQLException ex) {
                rollback(connection, ex);
                throw ex;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ password and queue notification", ex);
        }
    }

    /** Enables auth-id links in registration mails; {@code baseUrl} is the public URL of auth.php. */
    void configureAuthId(String baseUrl, String secret, long ttlSeconds) {
        if (secret == null || secret.length() < 32 || secret.startsWith("replace-")) {
            throw new IllegalArgumentException("authSecret must be a random value of at least 32 characters");
        }
        this.authSecret = secret;
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("authTtlMinutes must be positive");
        }
        this.authBaseUrl = AuthId.validateBaseUrl(baseUrl);
        this.authTtlSeconds = ttlSeconds;
    }

    private static final int MAIL_QUOTA = 5;
    private static final long MAIL_QUOTA_WINDOW_SECONDS = 3600;

    /** True if too many mails were queued for this address recently (mail-bombing protection). */
    boolean mailQuotaExceeded(String email, long now) {
        try (Connection connection = openConnection()) {
            return recentMailCount(connection, email, now) >= MAIL_QUOTA;
        } catch (SQLException ex) {
            throw storageFailure("Could not check mail quota", ex);
        }
    }

    private static int recentMailCount(Connection connection, String email, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM jserv_mail_outbox WHERE LOWER(recipient) = ? AND created_at > ?")) {
            statement.setString(1, email.toLowerCase(java.util.Locale.ROOT));
            statement.setLong(2, now - MAIL_QUOTA_WINDOW_SECONDS);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        }
    }

    private static void purgeExpiredTokens(Connection connection, long now) throws SQLException {
        for (String table : new String[] {"jserv_auth_ids", "jserv_password_resets"}) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE expires_at <= ?")) {
                statement.setLong(1, now);
                statement.executeUpdate();
            }
        }
        purgeUnactivatedAccounts(connection);
    }

    /** Removes accounts whose activation link expired unused, so names are not blocked indefinitely. */
    private static void purgeUnactivatedAccounts(Connection connection) throws SQLException {
        String stale = "SELECT username_key FROM jserv_chanserv_users WHERE activated = 0 "
                + "AND username_key NOT IN (SELECT username_key FROM jserv_auth_ids)";
        for (String table : new String[] {"jserv_chanserv_scram"}) {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM " + table + " WHERE username_key IN (" + stale + ")");
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM jserv_chanserv_users WHERE username_key IN (" + stale + ")");
        }
    }

    private static void deleteTokens(Connection connection, String usernameKey) throws SQLException {
        for (String table : new String[] {"jserv_auth_ids", "jserv_password_resets"}) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + table + " WHERE username_key = ?")) {
                statement.setString(1, usernameKey);
                statement.executeUpdate();
            }
        }
    }

    private static long accountId(Connection connection, String usernameKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT user_id FROM jserv_chanserv_users WHERE username_key = ?")) {
            statement.setString(1, usernameKey);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("Account vanished during registration");
                }
                return result.getLong(1);
            }
        }
    }

    private static void insertAuthId(Connection connection, String authId, String usernameKey,
            long createdAt, long expiresAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO jserv_auth_ids (token_hash, username_key, created_at, expires_at) VALUES (?, ?, ?, ?)")) {
            statement.setString(1, AuthId.hash(authId));
            statement.setString(2, usernameKey);
            statement.setLong(3, createdAt);
            statement.setLong(4, expiresAt);
            statement.executeUpdate();
        }
    }

    private static void insertMail(
            Connection connection, String id, String recipient, String subject, String body, long createdAt)
            throws SQLException {
        String sql = "INSERT INTO jserv_mail_outbox "
                + "(message_id, recipient, subject, body, created_at, status, attempts) "
                + "VALUES (?, ?, ?, ?, ?, 'pending', 0)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setString(2, recipient);
            statement.setString(3, subject);
            statement.setString(4, body);
            statement.setLong(5, createdAt);
            statement.executeUpdate();
        }
    }

    Optional<RegisteredChannel> channel(String name) {
        String sql = "SELECT channel_name, founder, registered_at, channel_flags "
                + "FROM jserv_chanserv_channels WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(name));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new RegisteredChannel(
                        result.getString("channel_name"),
                        result.getString("founder"),
                        result.getLong("registered_at"),
                        result.getLong("channel_flags")));
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read registered channel", ex);
        }
    }

    List<RegisteredChannel> registeredChannels() {
        String sql = "SELECT channel_name, founder, registered_at, channel_flags FROM jserv_chanserv_channels";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            List<RegisteredChannel> channels = new ArrayList<>();
            while (result.next()) {
                channels.add(new RegisteredChannel(result.getString("channel_name"),
                        result.getString("founder"), result.getLong("registered_at"),
                        result.getLong("channel_flags")));
            }
            return channels;
        } catch (SQLException ex) {
            throw storageFailure("Could not list registered channels", ex);
        }
    }

    boolean registerChannel(String name, String founder, long registeredAt) {
        return registerChannel(name, founder, registeredAt, CHAN_FLAGS_DEFAULT);
    }

    boolean registerChannel(String name, String founder, long registeredAt, long flags) {
        String sql = "INSERT INTO jserv_chanserv_channels "
                + "(channel_key, channel_name, founder, registered_at, channel_flags) VALUES (?, ?, ?, ?, ?)";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(name));
            statement.setString(2, name);
            statement.setString(3, founder);
            statement.setLong(4, registeredAt);
            statement.setLong(5, flags);
            statement.executeUpdate();
            return true;
        } catch (SQLException ex) {
            if (isUniqueViolation(ex) && channel(name).isPresent()) {
                return false;
            }
            throw storageFailure("Could not register channel", ex);
        }
    }

    boolean updateChannelFlags(String channel, long flags) {
        String sql = "UPDATE jserv_chanserv_channels SET channel_flags = ? WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, flags);
            statement.setString(2, key(channel));
            return statement.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ channel flags", ex);
        }
    }

    boolean suspendChannel(String channel, String suspendedBy, String reason, long suspendedAt) {
        String sql = "UPDATE jserv_chanserv_channels SET channel_flags = channel_flags | ?, "
                + "suspended_by = ?, suspend_reason = ?, suspended_at = ? WHERE channel_key = ? "
                + "AND (channel_flags & ?) = 0";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, CHAN_FLAG_SUSPENDED);
            statement.setString(2, suspendedBy);
            statement.setString(3, reason);
            statement.setLong(4, suspendedAt);
            statement.setString(5, key(channel));
            statement.setLong(6, CHAN_FLAG_SUSPENDED);
            return statement.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw storageFailure("Could not suspend ChanServ channel", ex);
        }
    }

    boolean unsuspendChannel(String channel) {
        String sql = "UPDATE jserv_chanserv_channels SET channel_flags = channel_flags & ?, "
                + "suspended_by = '', suspend_reason = '', suspended_at = 0 WHERE channel_key = ? "
                + "AND (channel_flags & ?) != 0";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, ~CHAN_FLAG_SUSPENDED);
            statement.setString(2, key(channel));
            statement.setLong(3, CHAN_FLAG_SUSPENDED);
            return statement.executeUpdate() == 1;
        } catch (SQLException ex) {
            throw storageFailure("Could not unsuspend ChanServ channel", ex);
        }
    }

    List<SuspendedChannel> suspendedChannels() {
        String sql = "SELECT channel_name, suspended_by, suspend_reason, suspended_at "
                + "FROM jserv_chanserv_channels WHERE (channel_flags & ?) != 0 ORDER BY channel_key";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, CHAN_FLAG_SUSPENDED);
            try (ResultSet result = statement.executeQuery()) {
                List<SuspendedChannel> channels = new ArrayList<>();
                while (result.next()) {
                    channels.add(new SuspendedChannel(result.getString(1), result.getString(2),
                            result.getString(3), result.getLong(4)));
                }
                return List.copyOf(channels);
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not list suspended ChanServ channels", ex);
        }
    }

    boolean renameChannel(String oldName, String newName) {
        String oldKey = key(oldName);
        String newKey = key(newName);
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                if (oldKey.equals(newKey)) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE jserv_chanserv_channels SET channel_name = ? WHERE channel_key = ?")) {
                        update.setString(1, newName);
                        update.setString(2, oldKey);
                        if (update.executeUpdate() != 1) {
                            connection.rollback();
                            return false;
                        }
                    }
                    connection.commit();
                    return true;
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO jserv_chanserv_channels "
                                + "(channel_key, channel_name, founder, registered_at, channel_flags, "
                                + "suspended_by, suspend_reason, suspended_at) "
                                + "SELECT ?, ?, founder, registered_at, channel_flags, "
                                + "suspended_by, suspend_reason, suspended_at "
                                + "FROM jserv_chanserv_channels WHERE channel_key = ?")) {
                    insert.setString(1, newKey);
                    insert.setString(2, newName);
                    insert.setString(3, oldKey);
                    if (insert.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }
                for (String table : List.of("jserv_chanserv_access", "jserv_chanserv_mode_policies",
                        "jserv_chanserv_channel_settings", "jserv_chanserv_bans")) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE " + table + " SET channel_key = ? WHERE channel_key = ?")) {
                        update.setString(1, newKey);
                        update.setString(2, oldKey);
                        update.executeUpdate();
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM jserv_chanserv_channels WHERE channel_key = ?")) {
                    delete.setString(1, oldKey);
                    delete.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException ex) {
                rollback(connection, ex);
                throw ex;
            }
        } catch (SQLException ex) {
            if (isUniqueViolation(ex) && channel(newName).isPresent()) {
                return false;
            }
            throw storageFailure("Could not rename registered ChanServ channel", ex);
        }
    }

    int accessLevel(String channel, String username) {
        String sql = "SELECT access_level FROM jserv_chanserv_access "
                + "WHERE channel_key = ? AND username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ channel access", ex);
        }
    }

    List<ChannelAccessSummary> channelAccessSummaries(String username) {
        String sql = "SELECT c.channel_name, c.founder, c.channel_flags, "
                + "COALESCE(a.access_level, 0), COALESCE(a.access_flags, 0) "
                + "FROM jserv_chanserv_channels c LEFT JOIN jserv_chanserv_access a "
                + "ON a.channel_key = c.channel_key AND a.username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                List<ChannelAccessSummary> summaries = new ArrayList<>();
                while (result.next()) {
                    summaries.add(new ChannelAccessSummary(
                            result.getString(1),
                            result.getString(2),
                            result.getLong(3),
                            result.getInt(4),
                            result.getLong(5)));
                }
                return List.copyOf(summaries);
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not summarize ChanServ channel access", ex);
        }
    }

    long accessFlags(String channel, String username) {
        String sql = "SELECT access_flags FROM jserv_chanserv_access "
                + "WHERE channel_key = ? AND username_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ channel access flags", ex);
        }
    }

    List<AccessEntry> accessList(String channel) {
        String sql = "SELECT username, access_level, access_flags FROM jserv_chanserv_access "
                + "WHERE channel_key = ? ORDER BY access_level DESC, username_key";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet result = statement.executeQuery()) {
                List<AccessEntry> entries = new ArrayList<>();
                while (result.next()) {
                    entries.add(new AccessEntry(result.getString(1), result.getInt(2), result.getLong(3)));
                }
                return List.copyOf(entries);
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not list ChanServ channel access", ex);
        }
    }

    List<ChannelBan> channelBans(String channel) {
        String sql = "SELECT mask, set_by, reason, created_at, expires_at FROM jserv_chanserv_bans "
                + "WHERE channel_key = ? ORDER BY created_at, mask_key";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet result = statement.executeQuery()) {
                List<ChannelBan> entries = new ArrayList<>();
                while (result.next()) {
                    entries.add(new ChannelBan(
                            result.getString("mask"),
                            result.getString("set_by"),
                            result.getString("reason"),
                            result.getLong("created_at"),
                            result.getLong("expires_at")));
                }
                return List.copyOf(entries);
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not list ChanServ channel bans", ex);
        }
    }

    boolean addChannelBan(String channel, String mask, String setBy, String reason, long createdAt) {
        return addChannelBan(channel, mask, setBy, reason, createdAt, 0);
    }

    boolean addChannelBan(
            String channel, String mask, String setBy, String reason, long createdAt, long expiresAt) {
        String sql = "INSERT INTO jserv_chanserv_bans "
                + "(channel_key, mask_key, mask, set_by, reason, created_at, expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, key(mask));
            statement.setString(3, mask);
            statement.setString(4, setBy);
            statement.setString(5, reason);
            statement.setLong(6, createdAt);
            statement.setLong(7, expiresAt);
            statement.executeUpdate();
            return true;
        } catch (SQLException ex) {
            if (isUniqueViolation(ex) && channelBans(channel).stream()
                    .anyMatch(ban -> key(ban.mask()).equals(key(mask)))) {
                return false;
            }
            throw storageFailure("Could not add ChanServ channel ban", ex);
        }
    }

    List<ExpiredChannelBan> expiredChannelBans(long now) {
        String sql = "SELECT c.channel_name, b.mask, b.set_by, b.reason, b.created_at, b.expires_at "
                + "FROM jserv_chanserv_bans b JOIN jserv_chanserv_channels c "
                + "ON b.channel_key = c.channel_key WHERE b.expires_at > 0 AND b.expires_at <= ? "
                + "ORDER BY b.expires_at";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, now);
            try (ResultSet result = statement.executeQuery()) {
                List<ExpiredChannelBan> bans = new ArrayList<>();
                while (result.next()) {
                    bans.add(new ExpiredChannelBan(result.getString(1),
                            new ChannelBan(result.getString(2), result.getString(3), result.getString(4),
                                    result.getLong(5), result.getLong(6))));
                }
                return List.copyOf(bans);
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not list expired ChanServ channel bans", ex);
        }
    }

    boolean removeChannelBan(String channel, String mask) {
        String sql = "DELETE FROM jserv_chanserv_bans WHERE channel_key = ? AND mask_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.setString(2, key(mask));
            return statement.executeUpdate() > 0;
        } catch (SQLException ex) {
            throw storageFailure("Could not remove ChanServ channel ban", ex);
        }
    }

    void removeAllChannelBans(String channel) {
        String sql = "DELETE FROM jserv_chanserv_bans WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw storageFailure("Could not clear ChanServ channel bans", ex);
        }
    }

    Optional<ChannelModePolicy> channelModePolicy(String channel) {
        String sql = "SELECT forced_modes, denied_modes, mode_key, mode_limit "
                + "FROM jserv_chanserv_mode_policies WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                int limit = result.getInt("mode_limit");
                Integer modeLimit = result.wasNull() ? null : limit;
                return Optional.of(new ChannelModePolicy(
                        result.getString("forced_modes"),
                        result.getString("denied_modes"),
                        result.getString("mode_key"),
                        modeLimit));
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ channel mode policy", ex);
        }
    }

    void setChannelModePolicy(
            String channel, String forcedModes, String deniedModes, String modeKey, Integer modeLimit) {
        String delete = "DELETE FROM jserv_chanserv_mode_policies WHERE channel_key = ?";
        String insert = "INSERT INTO jserv_chanserv_mode_policies "
                + "(channel_key, forced_modes, denied_modes, mode_key, mode_limit) VALUES (?, ?, ?, ?, ?)";
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement(delete)) {
                    statement.setString(1, key(channel));
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement(insert)) {
                    statement.setString(1, key(channel));
                    statement.setString(2, forcedModes);
                    statement.setString(3, deniedModes);
                    statement.setString(4, modeKey);
                    statement.setObject(5, modeLimit);
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException ex) {
                rollback(connection, ex);
                throw ex;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ channel mode policy", ex);
        }
    }

    Optional<String> channelSetting(String channel, String setting) {
        if (!"welcome".equals(setting) && !"comment".equals(setting) && !"topic".equals(setting)) {
            throw new IllegalArgumentException("Unknown ChanServ channel setting");
        }
        String sql = "SELECT " + setting + " FROM jserv_chanserv_channel_settings WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(result.getString(1));
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ channel setting", ex);
        }
    }

    void setChannelSetting(String channel, String setting, String value) {
        if (!"welcome".equals(setting) && !"comment".equals(setting) && !"topic".equals(setting)) {
            throw new IllegalArgumentException("Unknown ChanServ channel setting");
        }
        String update = "UPDATE jserv_chanserv_channel_settings SET " + setting + " = ? WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(update)) {
            statement.setString(1, value);
            statement.setString(2, key(channel));
            if (statement.executeUpdate() != 0) {
                return;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ channel setting", ex);
        }
        String insert = "INSERT INTO jserv_chanserv_channel_settings (channel_key, " + setting
                + ") VALUES (?, ?)";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(insert)) {
            statement.setString(1, key(channel));
            statement.setString(2, value);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw storageFailure("Could not save ChanServ channel setting", ex);
        }
    }

    int channelAutoLimit(String channel) {
        String sql = "SELECT autolimit FROM jserv_chanserv_channel_settings WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key(channel));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return DEFAULT_CHANNEL_AUTOLIMIT;
                }
                int autolimit = result.getInt(1);
                if (autolimit < 1) {
                    throw new IllegalStateException("Invalid stored ChanServ autolimit for " + channel);
                }
                return autolimit;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not read ChanServ autolimit", ex);
        }
    }

    void setChannelAutoLimit(String channel, int autolimit) {
        if (autolimit < 1 || autolimit > MAX_CHANNEL_AUTOLIMIT) {
            throw new IllegalArgumentException("ChanServ autolimit must be from 1 to 32767");
        }
        String update = "UPDATE jserv_chanserv_channel_settings SET autolimit = ? WHERE channel_key = ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(update)) {
            statement.setInt(1, autolimit);
            statement.setString(2, key(channel));
            if (statement.executeUpdate() != 0) {
                return;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ autolimit", ex);
        }
        String insert = "INSERT INTO jserv_chanserv_channel_settings (channel_key, autolimit) VALUES (?, ?)";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(insert)) {
            statement.setString(1, key(channel));
            statement.setInt(2, autolimit);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw storageFailure("Could not save ChanServ autolimit", ex);
        }
    }

    void setAccessLevel(String channel, String username, int level) {
        long flags = level == 0 ? 0 : accessFlags(channel, username) & ~CHANLEV_ROLE_FLAGS
                | roleFlag(level);
        setChanLev(channel, username, level, flags);
    }

    void setChanLev(String channel, String username, int level, long flags) {
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                if (level == 0 && flags == 0) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "DELETE FROM jserv_chanserv_access WHERE channel_key = ? AND username_key = ?")) {
                        statement.setString(1, key(channel));
                        statement.setString(2, key(username));
                        statement.executeUpdate();
                    }

                    connection.commit();
                    return;
                }
                String update = "UPDATE jserv_chanserv_access SET username = ?, access_level = ?, access_flags = ? "
                        + "WHERE channel_key = ? AND username_key = ?";
                try (PreparedStatement statement = connection.prepareStatement(update)) {
                    statement.setString(1, username);
                    statement.setInt(2, level);
                    statement.setLong(3, flags);
                    statement.setString(4, key(channel));
                    statement.setString(5, key(username));
                    if (statement.executeUpdate() == 0) {
                        String insert = "INSERT INTO jserv_chanserv_access "
                                + "(channel_key, username_key, username, access_level, access_flags) "
                                + "VALUES (?, ?, ?, ?, ?)";
                        try (PreparedStatement insertStatement = connection.prepareStatement(insert)) {
                            insertStatement.setString(1, key(channel));
                            insertStatement.setString(2, key(username));
                            insertStatement.setString(3, username);
                            insertStatement.setInt(4, level);
                            insertStatement.setLong(5, flags);
                            insertStatement.executeUpdate();
                        }
                    }
                }
                connection.commit();
            } catch (SQLException ex) {
                rollback(connection, ex);
                throw ex;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not update ChanServ channel access and flags", ex);
        }
    }

    private static long roleFlag(int storedLevel) {
        return switch (storedLevel) {
            case 1 -> CHANLEV_FLAG_VOICE;
            case 5 -> CHANLEV_FLAG_HALFOP;
            case 2 -> CHANLEV_FLAG_OP;
            case 3 -> CHANLEV_FLAG_MASTER;
            case 4, 6 -> CHANLEV_FLAG_OWNER;
            default -> 0;
        };
    }

    boolean removeChannel(String name) {
        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try {
                for (String table : List.of("jserv_chanserv_mode_policies", "jserv_chanserv_channel_settings",
                        "jserv_chanserv_bans", "jserv_chanserv_access")) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "DELETE FROM " + table + " WHERE channel_key = ?")) {
                        statement.setString(1, key(name));
                        statement.executeUpdate();
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM jserv_chanserv_channels WHERE channel_key = ?")) {
                    statement.setString(1, key(name));
                    boolean removed = statement.executeUpdate() > 0;
                    connection.commit();
                    return removed;
                }
            } catch (SQLException ex) {
                rollback(connection, ex);
                throw ex;
            }
        } catch (SQLException ex) {
            throw storageFailure("Could not drop registered channel", ex);
        }
    }

    private void initializeSchema() {
        try (Connection connection = openConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_users (
                      username_key VARCHAR(255) PRIMARY KEY,
                      username VARCHAR(255) NOT NULL,
                      email VARCHAR(320) NOT NULL,
                      password_salt VARCHAR(128) NOT NULL,
                      password_hash VARCHAR(128) NOT NULL,
                      created_at BIGINT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_channels (
                      channel_key VARCHAR(255) PRIMARY KEY,
                      channel_name VARCHAR(255) NOT NULL,
                      founder VARCHAR(255) NOT NULL,
                      registered_at BIGINT NOT NULL,
                      channel_flags BIGINT NOT NULL,
                      suspended_by VARCHAR(255) NOT NULL DEFAULT '',
                      suspend_reason TEXT NOT NULL DEFAULT '',
                      suspended_at BIGINT NOT NULL DEFAULT 0
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_access (
                      channel_key VARCHAR(255) NOT NULL,
                      username_key VARCHAR(255) NOT NULL,
                      username VARCHAR(255) NOT NULL,
                      access_level INTEGER NOT NULL,
                      access_flags BIGINT NOT NULL DEFAULT 0,
                      PRIMARY KEY (channel_key, username_key),
                      FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_mode_policies (
                      channel_key VARCHAR(255) PRIMARY KEY,
                      forced_modes VARCHAR(64) NOT NULL,
                      denied_modes VARCHAR(64) NOT NULL,
                      mode_key VARCHAR(255) NOT NULL,
                      mode_limit INTEGER,
                      FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_channel_settings (
                      channel_key VARCHAR(255) PRIMARY KEY,
                      welcome TEXT NOT NULL DEFAULT '',
                      comment TEXT NOT NULL DEFAULT '',
                      topic TEXT NOT NULL DEFAULT '',
                      autolimit INTEGER NOT NULL DEFAULT 5,
                      FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_bans (
                      channel_key VARCHAR(255) NOT NULL,
                      mask_key VARCHAR(255) NOT NULL,
                      mask VARCHAR(255) NOT NULL,
                      set_by VARCHAR(255) NOT NULL,
                      reason VARCHAR(300) NOT NULL,
                      created_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL DEFAULT 0,
                      PRIMARY KEY (channel_key, mask_key),
                      FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_chanserv_scram (
                      username_key VARCHAR(255) NOT NULL,
                      hash VARCHAR(16) NOT NULL,
                      salt VARCHAR(64) NOT NULL,
                      iterations INTEGER NOT NULL,
                      salted_password VARCHAR(128) NOT NULL,
                      PRIMARY KEY (username_key, hash)
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_hostserv_hosts (
                      username_key VARCHAR(255) PRIMARY KEY,
                      ident VARCHAR(10) NOT NULL,
                      host VARCHAR(63) NOT NULL,
                      changed_at BIGINT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_mail_outbox (
                      message_id VARCHAR(36) PRIMARY KEY,
                      recipient VARCHAR(320) NOT NULL,
                      subject VARCHAR(998) NOT NULL,
                      body TEXT NOT NULL,
                      created_at BIGINT NOT NULL,
                      status VARCHAR(16) NOT NULL,
                      attempts INTEGER NOT NULL,
                      sent_at BIGINT,
                      last_error TEXT
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_auth_ids (
                      token_hash VARCHAR(64) PRIMARY KEY,
                      username_key VARCHAR(255) NOT NULL,
                      created_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS jserv_password_resets (
                      token_hash VARCHAR(64) PRIMARY KEY,
                      username_key VARCHAR(255) NOT NULL,
                      expires_at BIGINT NOT NULL
                    )
                    """);
            ensureColumn(connection, "jserv_chanserv_users", "activated", "BIGINT NOT NULL DEFAULT 1");
            ensureColumn(connection, "jserv_chanserv_access", "access_flags", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_chanserv_channels", "channel_flags",
                    "BIGINT NOT NULL DEFAULT " + CHAN_FLAGS_DEFAULT);
            ensureColumn(connection, "jserv_chanserv_channels", "suspended_by", "VARCHAR(255) NOT NULL DEFAULT ''");
            ensureColumn(connection, "jserv_chanserv_channels", "suspend_reason", "TEXT NOT NULL DEFAULT ''");
            ensureColumn(connection, "jserv_chanserv_channels", "suspended_at", "BIGINT NOT NULL DEFAULT 0");
            ensureColumn(connection, "jserv_chanserv_channel_settings", "topic", "TEXT NOT NULL DEFAULT ''");
            ensureColumn(connection, "jserv_chanserv_channel_settings", "autolimit", "INTEGER NOT NULL DEFAULT 5");
            ensureColumn(connection, "jserv_chanserv_bans", "expires_at", "BIGINT NOT NULL DEFAULT 0");
            migrateAccountIds(connection);
            migrateChanLevRoleFlags(connection);
        } catch (SQLException ex) {
            throw storageFailure("Could not initialize ChanServ database schema", ex);
        }
    }

    private Connection openConnection() throws SQLException {
        return database.open();
    }

    private static boolean accountExists(Connection connection, String username) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM jserv_chanserv_users WHERE username_key = ?")) {
            statement.setString(1, key(username));
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static boolean isUniqueViolation(SQLException exception) {
        for (SQLException current = exception; current != null; current = current.getNextException()) {
            if ("23505".equals(current.getSQLState()) || current.getErrorCode() == 19) {
                return true;
            }
        }
        return false;
    }

    private static void rollback(Connection connection, SQLException cause) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            cause.addSuppressed(rollbackFailure);
        }
    }

    private static PasswordHash hashPassword(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return new PasswordHash(
                Base64.getEncoder().encodeToString(salt),
                Base64.getEncoder().encodeToString(derive(password, salt)));
    }

    private static boolean verifyPassword(String password, PasswordHash expected) {
        byte[] salt = Base64.getDecoder().decode(expected.salt());
        byte[] hash = Base64.getDecoder().decode(expected.hash());
        return MessageDigest.isEqual(hash, derive(password, salt));
    }

    private static byte[] derive(String password, byte[] salt) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PASSWORD_ITERATIONS, PASSWORD_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Could not hash ChanServ password", ex);
        } finally {
            spec.clearPassword();
        }
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT)
                .replace('[', '{')
                .replace(']', '}')
                .replace('\\', '|')
                .replace('^', '~');
    }

    private static IllegalStateException storageFailure(String message, SQLException cause) {
        return new IllegalStateException(message, cause);
    }
}
