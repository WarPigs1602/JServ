package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** G-Line state, hit counting and transaction log; ported from the newserv glines module. */
final class GlineStore {
    static final int MIN_REASON_LENGTH = 10;
    static final long MAX_DURATION = 90L * 86400;
    static final int MAX_USER_HITS = 100;
    static final int MAX_CHANNEL_HITS = 10;
    static final int MAX_LOG = 500;
    static final long CLEANUP_AGE = 7L * 86400;

    record Gline(String mask, String creator, String reason, long expire, long lastmod, boolean active) {
        boolean activeAt(long now) {
            return active && expire > now;
        }

        boolean badChannel() {
            return mask.startsWith("#") || mask.startsWith("&");
        }

        boolean realName() {
            return mask.startsWith("$R");
        }

        boolean hostMask() {
            return !badChannel() && !realName() && !isIpMask();
        }

        /** Nick part of a nick!user@host mask (as SpamScan sets them), or "*" for plain user@host masks. */
        String nickPart() {
            int bang = mask.indexOf('!');
            return bang < 0 ? "*" : mask.substring(0, bang);
        }

        String userPart() {
            int bang = mask.indexOf('!');
            return mask.substring(bang + 1, mask.indexOf('@'));
        }

        boolean isIpMask() {
            int at = mask.indexOf('@');
            return at >= 0 && parseCidr(mask.substring(at + 1)) != null;
        }
    }

    /** A committed change set; {@code before} holds the previous state of each touched mask (null if new). */
    record Transaction(int id, long time, String comment, List<Gline> glines, List<Gline> before,
            int userHits, int channelHits) {
    }

    record Cidr(int address, int bits) {
    }

    private final Database database;
    private final Map<String, Gline> glines = new TreeMap<>();
    private final List<Transaction> log = new ArrayList<>();
    private int nextId = 1;

    private static final Map<Database, GlineStore> SHARED = new java.util.concurrent.ConcurrentHashMap<>();

    /** One store per database, shared by OperServ and SpamScan. */
    static GlineStore shared(Database database) {
        return SHARED.computeIfAbsent(database, GlineStore::new);
    }

    private GlineStore(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_operserv_glines ("
                    + "mask_key VARCHAR(255) PRIMARY KEY, mask VARCHAR(255) NOT NULL, creator VARCHAR(64) NOT NULL, "
                    + "reason VARCHAR(512) NOT NULL, expire BIGINT NOT NULL, lastmod BIGINT NOT NULL, "
                    + "active INT NOT NULL)");
            try (ResultSet rows = statement.executeQuery(
                    "SELECT mask, creator, reason, expire, lastmod, active FROM jserv_operserv_glines")) {
                while (rows.next()) {
                    Gline gline = new Gline(rows.getString(1), rows.getString(2), rows.getString(3),
                            rows.getLong(4), rows.getLong(5), rows.getInt(6) != 0);
                    glines.put(key(gline.mask()), gline);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open G-Line storage", ex);
        }
    }

    static String key(String mask) {
        return mask.toLowerCase(Locale.ROOT);
    }

    /** Replaces the in-memory G-Lines with the stored ones. */
    synchronized void reload() {
        try (Connection connection = database.open(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT mask, creator, reason, expire, lastmod, active FROM jserv_operserv_glines")) {
            glines.clear();
            while (rows.next()) {
                Gline gline = new Gline(rows.getString(1), rows.getString(2), rows.getString(3),
                        rows.getLong(4), rows.getLong(5), rows.getInt(6) != 0);
                glines.put(key(gline.mask()), gline);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to load G-Lines", ex);
        }
    }

    /** Rewrites the stored G-Lines from the in-memory state. */
    synchronized void saveAll() {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (Statement delete = connection.createStatement();
                 PreparedStatement insert = connection.prepareStatement(
                         "INSERT INTO jserv_operserv_glines (mask_key, mask, creator, reason, expire, lastmod, "
                                 + "active) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                delete.executeUpdate("DELETE FROM jserv_operserv_glines");
                for (Gline gline : glines.values()) {
                    insert.setString(1, key(gline.mask()));
                    insert.setString(2, gline.mask());
                    insert.setString(3, gline.creator());
                    insert.setString(4, gline.reason());
                    insert.setLong(5, gline.expire());
                    insert.setLong(6, gline.lastmod());
                    insert.setInt(7, gline.active() ? 1 : 0);
                    insert.executeUpdate();
                }
                connection.commit();
            } catch (SQLException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save G-Lines", ex);
        }
    }

    synchronized Gline find(String mask) {
        return glines.get(key(mask));
    }

    synchronized Collection<Gline> all() {
        return new ArrayList<>(glines.values());
    }

    synchronized void put(Gline gline) {
        glines.put(key(gline.mask()), gline);
        try (Connection connection = database.open();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_operserv_glines WHERE mask_key = ?");
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO jserv_operserv_glines (mask_key, mask, creator, reason, expire, lastmod, active) "
                             + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            delete.setString(1, key(gline.mask()));
            delete.executeUpdate();
            insert.setString(1, key(gline.mask()));
            insert.setString(2, gline.mask());
            insert.setString(3, gline.creator());
            insert.setString(4, gline.reason());
            insert.setLong(5, gline.expire());
            insert.setLong(6, gline.lastmod());
            insert.setInt(7, gline.active() ? 1 : 0);
            insert.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save G-Line", ex);
        }
    }

    synchronized void remove(String mask) {
        glines.remove(key(mask));
        try (Connection connection = database.open();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_operserv_glines WHERE mask_key = ?")) {
            delete.setString(1, key(mask));
            delete.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to remove G-Line", ex);
        }
    }

    /** Drops G-Lines whose lifetime ended and returns the number of G-Lines removed. */
    synchronized int removeOlder(long now, boolean inactiveOnly) {
        int count = 0;
        for (Gline gline : all()) {
            boolean stale = inactiveOnly
                    ? !gline.activeAt(now) && gline.lastmod() < now - CLEANUP_AGE
                    : gline.expire() <= now - CLEANUP_AGE;
            if (stale) {
                remove(gline.mask());
                count++;
            }
        }
        return count;
    }

    synchronized Transaction commit(String comment, List<Gline> changed, List<Gline> before, int users,
            int channels, long now) {
        Transaction transaction = new Transaction(nextId++, now, comment, List.copyOf(changed),
                new ArrayList<>(before), users, channels);
        log.add(transaction);
        if (log.size() > MAX_LOG) {
            log.remove(0);
        }
        return transaction;
    }

    synchronized List<Transaction> log() {
        return new ArrayList<>(log);
    }

    synchronized Transaction transaction(int id) {
        return log.stream().filter(transaction -> transaction.id() == id).findFirst().orElse(null);
    }

    // ------------------------------------------------------------- sanity

    /** Returns null for a sane G-Line, otherwise the reason it is refused. */
    static String sanityProblem(Gline gline, long now) {
        if (gline.reason() == null || gline.reason().length() < MIN_REASON_LENGTH) {
            return "G-Line reason is too short.";
        }
        if (gline.expire() - now > MAX_DURATION) {
            return "G-Line duration is too long.";
        }
        String mask = gline.mask();
        if (gline.realName() && mask.length() <= 2) {
            return "Matches all realnames.";
        }
        if (mask.equals("#*") || mask.equals("&*")) {
            return "Matches all local/non-local channels.";
        }
        if (gline.badChannel() || gline.realName()) {
            return null;
        }
        int at = mask.indexOf('@');
        String host = mask.substring(at + 1);
        if (gline.nickPart().length() > 30 || gline.userPart().length() > 10 || host.length() > 63) {
            return "Hostmask components are too long.";
        }
        Cidr cidr = parseCidr(host);
        if (cidr != null) {
            return cidr.bits() < 16 ? "CIDR mask too wide." : null;
        }
        int plain = 0;
        for (String part : host.split("\\.", -1)) {
            if (!part.contains("*") && !part.contains("?")) {
                plain++;
            }
        }
        return plain < 2 ? "Needs at least 2 non-wildcarded host components." : null;
    }

    /** Returns null if the mask is not a valid G-Line mask. */
    static String normalize(String mask) {
        if (mask.isEmpty() || mask.length() > 200 || mask.startsWith("+") || mask.startsWith("-")
                || mask.startsWith("%") || mask.startsWith("!")
                || mask.chars().anyMatch(c -> Character.isISOControl(c) || c == ' ' || c == ':')) {
            return null;
        }
        if (mask.startsWith("#") || mask.startsWith("&")) {
            return mask;
        }
        if (mask.startsWith("$R")) {
            return mask.length() > 2 ? mask : null;
        }
        int at = mask.indexOf('@');
        int bang = mask.indexOf('!');
        boolean nickOk = bang < 0 || (bang > 0 && bang < at - 1 && mask.indexOf('!', bang + 1) < 0);
        if (at <= 0 || at == mask.length() - 1 || mask.indexOf('@', at + 1) >= 0 || !nickOk) {
            return null;
        }
        return mask;
    }

    // --------------------------------------------------------------- hits

    static boolean matchesUser(Gline gline, P10User user) {
        if (gline.badChannel()) {
            return false;
        }
        if (gline.realName()) {
            return glob(gline.mask().substring(2)).matcher(user.realName()).matches();
        }
        int at = gline.mask().indexOf('@');
        String hostMask = gline.mask().substring(at + 1);
        if (!glob(gline.nickPart()).matcher(user.nick()).matches()
                || !glob(gline.userPart()).matcher(user.ident()).matches()) {
            return false;
        }
        Cidr cidr = parseCidr(hostMask);
        if (cidr != null) {
            Cidr address = parseCidr(user.host() + "/32");
            return address != null && prefixEquals(address.address(), cidr.address(), cidr.bits());
        }
        return glob(hostMask).matcher(user.host()).matches();
    }

    static int channelHits(Gline gline, Collection<P10Channel> channels) {
        if (!gline.badChannel()) {
            return 0;
        }
        Pattern pattern = glob(gline.mask());
        return (int) channels.stream().filter(channel -> pattern.matcher(channel.name()).matches()).count();
    }

    static Cidr parseCidr(String text) {
        String[] parts = text.split("/", 2);
        String[] octets = parts[0].split("\\.", -1);
        if (octets.length != 4) {
            return null;
        }
        int address = 0;
        try {
            for (String octet : octets) {
                if (octet.isEmpty() || octet.length() > 3) {
                    return null;
                }
                int value = Integer.parseInt(octet);
                if (value < 0 || value > 255) {
                    return null;
                }
                address = (address << 8) | value;
            }
            int bits = parts.length > 1 ? Integer.parseInt(parts[1]) : 32;
            return bits < 0 || bits > 32 ? null : new Cidr(address, bits);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean prefixEquals(int a, int b, int bits) {
        return bits == 0 || (a >>> (32 - bits)) == (b >>> (32 - bits));
    }

    static Pattern glob(String mask) {
        StringBuilder regex = new StringBuilder();
        for (char c : mask.toCharArray()) {
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                default -> regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE);
    }

    static long parseDuration(String text) {
        try {
            long total = 0;
            long number = 0;
            boolean digits = false;
            for (char c : text.toCharArray()) {
                if (Character.isDigit(c)) {
                    number = Math.addExact(Math.multiplyExact(number, 10), c - '0');
                    digits = true;
                    continue;
                }
                long factor = switch (c) {
                    case 's' -> 1;
                    case 'm' -> 60;
                    case 'h' -> 3600;
                    case 'd' -> 86400;
                    case 'w' -> 7 * 86400;
                    default -> 0;
                };
                if (!digits || factor == 0) {
                    return -1;
                }
                total = Math.addExact(total, Math.multiplyExact(number, factor));
                number = 0;
                digits = false;
            }
            return Math.addExact(total, number);
        } catch (ArithmeticException ex) {
            return -1;
        }
    }
}
