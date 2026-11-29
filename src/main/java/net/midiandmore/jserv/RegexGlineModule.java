package net.midiandmore.jserv;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.CRC32;

/**
 * REGEXGLINE, REGEXDELGLINE, REGEXGLIST, REGEXSPEW, REGEXIDLOOKUP and REGEXRESCAN; ported from the newserv
 * regexgline module. Patterns use RE2 syntax (no back references or look-around) so that operator supplied
 * expressions cannot cause catastrophic backtracking. They are matched case-insensitively against
 * {@code nick!ident@host\rrealname}.
 */
final class RegexGlineModule implements OperServModule {
    private static final Logger LOG = Logger.getLogger(RegexGlineModule.class.getName());

    private static final int INSTANT_IDENT_GLINE = 1;
    private static final int INSTANT_HOST_GLINE = 2;
    private static final int INSTANT_KILL = 3;
    private static final int DELAYED_IDENT_GLINE = 4;
    private static final int DELAYED_HOST_GLINE = 5;
    private static final int DELAYED_KILL = 6;

    private static final int MIN_MASK_LENGTH = 5;
    private static final int MAX_MASK_LENGTH = 512;
    private static final int MAX_REASON_LENGTH = 255;
    private static final int MIN_DELAY = 5;
    private static final int MAX_RANDOM_DELAY = 15;
    private static final long NICK_GLINE_DURATION = 3600;
    private static final int FLOOD_LIMIT = 625 * 8;
    private static final long FLUSH_INTERVAL = 60;
    private static final String RESERVED_NICK_CLASS = "reservednick";
    private static final List<String> CLASSES = List.of("drone", "proxy", "spam", "other", RESERVED_NICK_CLASS);
    private static final String LIST_HEADER =
            " ID       Expires              Set by          Class    Type  Last seen (ago)      Hits(p) Hits    Reason";

    private static final class Rg {
        private final int id;
        private final String mask;
        private final String setBy;
        private final String reason;
        private final long expires;
        private final int type;
        private final String className;
        private final Pattern regex;
        private final long glineId;
        private long hits;
        private long hitsSaved;
        private long lastSeen;
        private boolean dirty;

        private Rg(int id, String mask, String setBy, String reason, long expires, int type, String className,
                Pattern regex, long lastSeen, long hitsSaved) {
            this.id = id;
            this.mask = mask;
            this.setBy = setBy;
            this.reason = reason;
            this.expires = expires;
            this.type = type;
            this.className = className;
            this.regex = regex;
            this.lastSeen = lastSeen;
            this.hitsSaved = hitsSaved;
            CRC32 crc = new CRC32();
            crc.update(("jserv regexgline " + mask + " " + setBy + " " + reason + " " + expires + " " + type)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            this.glineId = crc.getValue();
        }

        private String typeLabel() {
            String label = switch (type) {
                case INSTANT_IDENT_GLINE -> "igu";
                case INSTANT_HOST_GLINE -> "igh";
                case INSTANT_KILL -> "ik";
                case DELAYED_IDENT_GLINE -> "dgu";
                case DELAYED_HOST_GLINE -> "dgh";
                case DELAYED_KILL -> "dk";
                default -> "??";
            };
            return type + ":" + label;
        }
    }

    private record Punishment(P10User user, Rg rg, int type) {
    }

    private record Delay(String numeric, Rg rg, int type, long runAt) {
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("regexgline", OperServService.NO_OPER, 5,
                    "Usage: regexgline <regex> <duration> <type> <class> <reason>\n"
                            + "Adds a new regular expression pattern.\n"
                            + "Duration is represented as 3d, 12h etc.\n"
                            + "Class is one of the following: " + String.join(" ", CLASSES) + "\n"
                            + "Type is an integer which represents the following:\n"
                            + "1 - Instant USER@IP GLINE (igu)\n"
                            + "2 - Instant *@IP GLINE (igh)\n"
                            + "3 - Instant KILL (ik)\n"
                            + "4 - Delayed USER@IP GLINE (dgu)\n"
                            + "5 - Delayed *@IP GLINE (dgh)\n"
                            + "6 - Delayed KILL (dk)\n"
                            + "Note that some classes may have additional side effects (e.g. 'reservednick' "
                            + "also sets nick style glines).\n"
                            + "Patterns use RE2 syntax and are matched against nick!user@host<CR>realname."),
            new Spec("regexdelgline", OperServService.NO_OPER, 1,
                    "Usage: regexdelgline <pattern>\nDeletes a regular expression pattern."),
            new Spec("regexglist", OperServService.NO_OPER, 1,
                    "Usage: regexglist <pattern>\nLists regular expression patterns."),
            new Spec("regexspew", OperServService.NO_OPER, 1,
                    "Usage: regexspew <pattern>\nLists users currently on the network which match the given pattern."),
            new Spec("regexidlookup", OperServService.NO_OPER, 1,
                    "Usage: regexidlookup <id>\nFinds a regular expression pattern by its ID number."),
            new Spec("regexrescan", OperServService.NO_OPER, 1,
                    "Usage: regexrescan ?-g?\nRescans the net for missed clients, optionally glining matches (used for debugging)."));

    private final Database database;
    private final int maxCasualties;
    private final int maxSpew;
    private final long expiryTime;
    private final int maxPerGline;
    private final List<Rg> list = new ArrayList<>();
    private final List<Delay> delays = new ArrayList<>();
    private int highestId;
    private long flood;
    private long disabledUntil;
    private long nextFlush = Instant.now().getEpochSecond() + FLUSH_INTERVAL;

    RegexGlineModule(Database database, Map<String, String> options) {
        this.database = database;
        this.maxCasualties = intOption(options, "regexMaxCasualties", 5000, 1, 1_000_000);
        this.maxSpew = intOption(options, "regexMaxSpew", 300, 1, 10_000);
        this.expiryTime = intOption(options, "regexExpiryTime", 1800, 60, 90 * 86400);
        this.maxPerGline = intOption(options, "regexMaxPerGline", 5, 1, 1000);
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_regexglines ("
                    + "id INTEGER PRIMARY KEY, gline TEXT NOT NULL, setby VARCHAR(64) NOT NULL, "
                    + "reason VARCHAR(255) NOT NULL, expires BIGINT NOT NULL, type INTEGER NOT NULL, "
                    + "class VARCHAR(32) NOT NULL, lastseen BIGINT NOT NULL DEFAULT 0, hits BIGINT NOT NULL DEFAULT 0)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_regexgline_log ("
                    + "host VARCHAR(512) NOT NULL, account VARCHAR(64) NOT NULL, event VARCHAR(64) NOT NULL, "
                    + "arg TEXT NOT NULL, ts BIGINT NOT NULL)");
            long now = Instant.now().getEpochSecond();
            try (ResultSet rows = statement.executeQuery(
                    "SELECT id, gline, setby, reason, expires, type, class, lastseen, hits FROM jserv_regexglines")) {
                while (rows.next()) {
                    highestId = Math.max(highestId, rows.getInt(1));
                    Pattern regex = compile(rows.getString(2));
                    if (regex == null || rows.getLong(5) <= now) {
                        continue;
                    }
                    insertSorted(new Rg(rows.getInt(1), rows.getString(2), rows.getString(3), rows.getString(4),
                            rows.getLong(5), rows.getInt(6), rows.getString(7), regex, rows.getLong(8),
                            rows.getLong(9)));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open regexgline storage", ex);
        }
    }

    private static int intOption(Map<String, String> options, String name, int fallback, int min, int max) {
        try {
            int value = Integer.parseInt(options.getOrDefault(name, String.valueOf(fallback)));
            if (value < min || value > max) {
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be a number");
        }
    }

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public void close() {
        flushHits();
    }

    // ----------------------------------------------------------------- events

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        P10User user = null;
        if (event instanceof P10Event.UserIntroduced introduced) {
            user = introduced.user();
        } else if (event instanceof P10Event.NickChanged changed) {
            user = changed.current();
        }
        if (user == null || list.isEmpty() || ignorable(host, context, user)) {
            return;
        }
        String subject = subject(user);
        for (Rg rg : List.copyOf(list)) {
            if (rg.regex.matcher(subject).find()) {
                List<Punishment> queue = new ArrayList<>();
                dogline(host, context, queue, user, rg);
                flush(host, context, queue);
                break;
            }
        }
    }

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        for (Rg rg : List.copyOf(list)) {
            if (rg.expires <= now) {
                list.remove(rg);
                deleteById(rg.id);
            }
        }
        for (Delay delay : List.copyOf(delays)) {
            if (delay.runAt() <= now) {
                delays.remove(delay);
                runDelay(host, context, delay);
            }
        }
        if (now >= nextFlush) {
            nextFlush = now + FLUSH_INTERVAL;
            flushHits();
        }
    }

    // --------------------------------------------------------------- commands

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "regexgline" -> args.length < 5 ? host.usage(context, actor, command)
                    : add(host, context, actor, command, args);
            case "regexdelgline" -> args.length < 1 ? host.usage(context, actor, command)
                    : delete(host, context, actor, args[0]);
            case "regexglist" -> listGlines(host, context, actor, args);
            case "regexspew" -> args.length < 1 ? host.usage(context, actor, command)
                    : spew(host, context, actor, args[0]);
            case "regexidlookup" -> args.length < 1 ? host.usage(context, actor, command)
                    : lookupId(host, context, actor, args[0]);
            default -> rescan(host, context, actor, args);
        };
    }

    private boolean add(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        String regex = args[0];
        String typeText = args[2];
        if (!typeText.matches("[1-6]")) {
            host.tell(context, actor, "Invalid type specified!");
            return host.usage(context, actor, command);
        }
        String className = args[3].toLowerCase(Locale.ROOT);
        if (!CLASSES.contains(className)) {
            host.tell(context, actor, "Bad class supplied.");
            return host.usage(context, actor, command);
        }
        long duration = GlineStore.parseDuration(args[1]);
        if (duration <= 0) {
            host.tell(context, actor, "Invalid duration specified!");
            return host.usage(context, actor, command);
        }
        String reason = args[4].length() > MAX_REASON_LENGTH ? args[4].substring(0, MAX_REASON_LENGTH) : args[4];
        if (list.stream().anyMatch(rg -> rg.mask.equalsIgnoreCase(regex))) {
            host.tell(context, actor, "That regexgline already exists!");
            return false;
        }
        Pattern pattern = regex.length() < MIN_MASK_LENGTH || regex.length() > MAX_MASK_LENGTH ? null : compile(regex);
        if (pattern == null) {
            host.tell(context, actor, "Error in expression.");
            return false;
        }
        int count = countMatches(context, pattern);
        if (count >= maxCasualties) {
            host.tell(context, actor, "That expression would hit too many users (" + count + ")!");
            return false;
        }
        long now = Instant.now().getEpochSecond();
        Rg rg = new Rg(++highestId, regex, actor.nick(), reason, now + duration, Integer.parseInt(typeText),
                className, pattern, 0, 0);
        try (Connection connection = database.open();
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO jserv_regexglines (id, gline, setby, reason, expires, type, class, lastseen, hits) "
                             + "VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0)")) {
            insert.setInt(1, rg.id);
            insert.setString(2, rg.mask);
            insert.setString(3, rg.setBy);
            insert.setString(4, rg.reason);
            insert.setLong(5, rg.expires);
            insert.setInt(6, rg.type);
            insert.setString(7, rg.className);
            insert.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save regexgline", ex);
        }
        insertSorted(rg);
        List<Punishment> queue = new ArrayList<>();
        for (P10User user : context.networkState().users()) {
            if (!ignorable(host, context, user) && pattern.matcher(subject(user)).find()) {
                dogline(host, context, queue, user, rg);
            }
        }
        flush(host, context, queue);
        log(actor, "regexgline", regex + " " + duration + " " + count + " " + className + " " + reason);
        String expires = RequestService.duration(duration);
        String summary = regex + " (class: " + className + ", expires in: " + expires + ", hit " + count
                + " user" + (count != 1 ? "s" : "") + "): " + reason;
        host.tell(context, actor, "Added regexgline: " + summary);
        host.wall(context, OperServService.NO_OPER, OperServService.NL_GLINES,
                host.describe(actor) + " added regexgline: " + summary);
        return true;
    }

    private boolean delete(Host host, ServiceContext context, P10User actor, String mask) {
        log(actor, "regexdelgline", mask);
        List<Rg> matching = list.stream().filter(rg -> rg.mask.equalsIgnoreCase(mask)).toList();
        for (Rg rg : matching) {
            list.remove(rg);
            deleteById(rg.id);
        }
        if (matching.isEmpty()) {
            host.tell(context, actor, "No glines matched: " + mask);
            return true;
        }
        host.tell(context, actor, "Deleted (matched: " + matching.size() + ").");
        host.wall(context, OperServService.NO_OPER, OperServService.NL_GLINES,
                host.describe(actor) + " removed regexgline: " + mask);
        return true;
    }

    private boolean listGlines(Host host, ServiceContext context, P10User actor, String[] args) {
        Pattern filter = null;
        if (args.length > 0) {
            filter = compile(args[0]);
            if (filter == null) {
                host.tell(context, actor, "Error compiling expression " + args[0]);
                return false;
            }
        }
        log(actor, "regexglist", args.length > 0 ? args[0] : "");
        host.tell(context, actor, LIST_HEADER);
        for (Rg rg : list) {
            if (filter == null || filter.matcher(rg.mask).find()) {
                display(host, context, actor, rg);
            }
        }
        host.tell(context, actor, "Done.");
        return true;
    }

    private void display(Host host, ServiceContext context, P10User actor, Rg rg) {
        long now = Instant.now().getEpochSecond();
        String seen = rg.lastSeen == 0 ? "(never)" : RequestService.duration(now - rg.lastSeen);
        host.tell(context, actor, rg.mask);
        host.tell(context, actor, String.format(Locale.ROOT, " %08x %-20s %-15s %-8s %-5s %-20s %-7d %-7d %s",
                rg.glineId, RequestService.duration(rg.expires - now), rg.setBy, rg.className, rg.typeLabel(), seen,
                rg.hitsSaved, rg.hits, rg.reason));
        host.tell(context, actor, "-".repeat(129));
    }

    private boolean lookupId(Host host, ServiceContext context, P10User actor, String text) {
        if (!text.matches("[0-9a-fA-F]{8}")) {
            host.tell(context, actor, "Invalid gline id!");
            return false;
        }
        long id = Long.parseLong(text, 16);
        host.tell(context, actor, LIST_HEADER);
        for (Rg rg : list) {
            if (rg.glineId == id) {
                display(host, context, actor, rg);
            }
        }
        host.tell(context, actor, "Done.");
        return true;
    }

    private boolean spew(Host host, ServiceContext context, P10User actor, String expression) {
        Pattern pattern = compile(expression);
        if (pattern == null) {
            host.tell(context, actor, "Error compiling expression " + expression);
            return false;
        }
        log(actor, "regexspew", expression);
        Map<String, Integer> channelCounts = new java.util.HashMap<>();
        for (P10Channel channel : context.networkState().channels()) {
            for (String numeric : channel.memberNumerics()) {
                channelCounts.merge(numeric, 1, Integer::sum);
            }
        }
        int counter = 0;
        for (P10User user : context.networkState().users()) {
            String subject = subject(user);
            Matcher matcher = pattern.matcher(subject);
            if (!matcher.find()) {
                continue;
            }
            if (counter == maxSpew) {
                host.tell(context, actor, "Reached maximum spew count (" + maxSpew + ") - aborting display.");
            } else if (counter < maxSpew) {
                String marked = subject.substring(0, matcher.start()) + "\u0002"
                        + subject.substring(matcher.start(), matcher.end()) + "\u0002"
                        + subject.substring(matcher.end());
                int split = marked.indexOf('\r');
                String mask = split < 0 ? marked : marked.substring(0, split);
                String realName = split < 0 ? "" : marked.substring(split + 1);
                host.tell(context, actor, mask.replace("\r", "") + " (" + realName.replace("\r", "") + ") ("
                        + channelCounts.getOrDefault(user.numeric(), 0) + "c)");
            }
            counter++;
        }
        host.tell(context, actor, "Done - " + counter + " matches.");
        return true;
    }

    private boolean rescan(Host host, ServiceContext context, P10User actor, String[] args) {
        boolean gline = args.length > 0 && args[0].equals("-g");
        int count = 0;
        List<Punishment> queue = new ArrayList<>();
        if (gline) {
            host.tell(context, actor, "G-line mode activated.");
        }
        host.tell(context, actor, "Beginning scan, this may take a while...");
        for (P10User user : context.networkState().users()) {
            if (ignorable(host, context, user)) {
                continue;
            }
            String subject = subject(user);
            for (Rg rg : list) {
                if (rg.regex.matcher(subject).find()) {
                    count++;
                    if (gline) {
                        dogline(host, context, queue, user, rg);
                    }
                    break;
                }
            }
        }
        host.tell(context, actor, "Scan completed, " + count + " hits.");
        flush(host, context, queue);
        return true;
    }

    // ------------------------------------------------------------- enforcement

    private int dogline(Host host, ServiceContext context, List<Punishment> queue, P10User user, Rg rg) {
        long now = Instant.now().getEpochSecond();
        if (now < disabledUntil) {
            return 0;
        }
        if (now > flood) {
            flood = now;
        } else if ((flood - now) / 8 > FLOOD_LIMIT) {
            disabledUntil = now + 3600;
            flood = now;
            host.wall(context, OperServService.NO_OPER, OperServService.NL_MANAGEMENT,
                    "WARNING! REGEXGLINE DISABLED FOR AN HOUR DUE TO NETWORK WIDE LOOKING GLINE!");
            return 0;
        }
        int count = applyHit(host, context, queue, user, rg);
        flood += count;
        return count;
    }

    private int applyHit(Host host, ServiceContext context, List<Punishment> queue, P10User user, Rg rg) {
        rg.hits++;
        rg.hitsSaved++;
        rg.lastSeen = Instant.now().getEpochSecond();
        rg.dirty = true;
        int count = 0;
        boolean alwaysUser = false;
        if (rg.type == INSTANT_HOST_GLINE) {
            count = hostCount(context, user, false);
        }
        if (rg.type == INSTANT_IDENT_GLINE || count > maxPerGline) {
            count = hostCount(context, user, true);
            alwaysUser = true;
        }
        if (rg.className.equals(RESERVED_NICK_CLASS)) {
            glineByNick(host, context, user, NICK_GLINE_DURATION,
                    "AUTO " + rg.reason + " (ID: " + id(rg) + ")", false, true);
        }
        boolean validDelay = rg.type == INSTANT_KILL || rg.type == DELAYED_IDENT_GLINE
                || rg.type == DELAYED_HOST_GLINE || rg.type == DELAYED_KILL;
        if (validDelay || count > maxPerGline) {
            queue.add(new Punishment(user, rg, validDelay ? rg.type : INSTANT_KILL));
            return count;
        }
        if (rg.type == INSTANT_IDENT_GLINE) {
            host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS, describe(host, user)
                    + " matched user@host gline regex " + id(rg) + " (class: " + rg.className + ", hit " + count
                    + " user" + (count != 1 ? "s" : "") + ")");
        } else if (rg.type == INSTANT_HOST_GLINE) {
            host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS, describe(host, user)
                    + " matched *@host gline regex " + id(rg) + " (class: " + rg.className + ", hit " + count
                    + " user" + (count != 1 ? "s" : "") + ")");
        } else {
            return 0;
        }
        glineByNick(host, context, user, expiryTime, "AUTO: " + rg.reason + " (ID: " + id(rg) + ")",
                alwaysUser, false);
        return count;
    }

    private void flush(Host host, ServiceContext context, List<Punishment> queue) {
        long now = Instant.now().getEpochSecond();
        for (Punishment punishment : queue) {
            P10User user = punishment.user();
            if (punishment.type() == INSTANT_KILL) {
                host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS, describe(host, user)
                        + " matched kill regex " + id(punishment.rg()) + " (class: " + punishment.rg().className + ")");
                kill(context, user, punishment.rg());
            } else {
                delays.add(new Delay(user.numeric(), punishment.rg(), punishment.type(),
                        now + MIN_DELAY + ThreadLocalRandom.current().nextInt(MAX_RANDOM_DELAY)));
            }
        }
    }

    private void runDelay(Host host, ServiceContext context, Delay delay) {
        P10User user = context.networkState().userByNumeric(delay.numeric()).orElse(null);
        Rg rg = delay.rg();
        if (user == null || !list.contains(rg) || !rg.regex.matcher(subject(user)).find()) {
            return;
        }
        int count = 0;
        boolean alwaysUser = false;
        if (delay.type() == DELAYED_HOST_GLINE) {
            count = hostCount(context, user, false);
        }
        if (delay.type() == DELAYED_IDENT_GLINE || count > maxPerGline) {
            count = hostCount(context, user, true);
            alwaysUser = true;
        }
        if (delay.type() == DELAYED_KILL || count > maxPerGline) {
            host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS, describe(host, user)
                    + " matched delayed kill regex " + id(rg) + " (class: " + rg.className + ")");
            kill(context, user, rg);
            return;
        }
        String kind = delay.type() == DELAYED_IDENT_GLINE ? "user@host" : "*@host";
        host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS, describe(host, user)
                + " matched delayed " + kind + " gline regex " + id(rg) + " (class: " + rg.className + ", hit "
                + count + " user" + (count != 1 ? "s" : "") + ")");
        glineByNick(host, context, user, expiryTime, "AUTO: " + rg.reason + " (ID: " + id(rg) + ")",
                alwaysUser, false);
    }

    private static void kill(ServiceContext context, P10User user, Rg rg) {
        if (context.networkState().userByNumeric(user.numeric()).isPresent()) {
            context.killUser(user.numeric(), rg.reason + " (ID: " + id(rg) + ")");
        }
    }

    private void glineByNick(Host host, ServiceContext context, P10User user, long duration, String reason,
            boolean alwaysUser, boolean alwaysNick) {
        String mask;
        if (alwaysNick) {
            mask = user.nick() + "!*@*";
        } else {
            boolean ipv4 = GlineStore.parseCidr(user.ipAddress()) != null;
            mask = (alwaysUser ? user.ident() : "*") + "@" + (ipv4 ? user.ipAddress() : user.host());
        }
        if (GlineStore.normalize(mask) == null) {
            LOG.log(Level.WARNING, "Not setting an automatic G-Line with the unusable mask {0}", mask);
            return;
        }
        long now = Instant.now().getEpochSecond();
        GlineStore.Gline existing = host.glines().find(mask);
        if (existing != null && existing.activeAt(now) && existing.expire() >= now + duration) {
            return;
        }
        host.applyGline(context, new GlineStore.Gline(mask, "regexgline",
                reason.length() > MAX_REASON_LENGTH ? reason.substring(0, MAX_REASON_LENGTH) : reason,
                now + duration, now, true));
    }

    // ----------------------------------------------------------------- helpers

    private boolean ignorable(Host host, ServiceContext context, P10User user) {
        if (user.modes().contains('o') || host.isService(context, user)) {
            return true;
        }
        return context.networkState().serverByNumeric(user.serverNumeric())
                .map(server -> server.modes().contains('s')).orElse(false);
    }

    private static int hostCount(ServiceContext context, P10User user, boolean sameIdent) {
        int count = 0;
        for (P10User candidate : context.networkState().users()) {
            if (candidate.host().equalsIgnoreCase(user.host())
                    && (!sameIdent || candidate.ident().equalsIgnoreCase(user.ident()))) {
                count++;
            }
        }
        return count;
    }

    private int countMatches(ServiceContext context, Pattern pattern) {
        int count = 0;
        for (P10User user : context.networkState().users()) {
            if (pattern.matcher(subject(user)).find()) {
                count++;
            }
        }
        return count;
    }

    private static String subject(P10User user) {
        return user.nick() + "!" + user.ident() + "@" + user.host() + "\r" + user.realName();
    }

    private static String describe(Host host, P10User user) {
        return host.describe(user) + " r(" + user.realName() + ")";
    }

    private static String id(Rg rg) {
        return String.format(Locale.ROOT, "%08x", rg.glineId);
    }

    private static Pattern compile(String expression) {
        try {
            return Pattern.compile(expression, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException ex) {
            return null;
        }
    }

    private void insertSorted(Rg rg) {
        list.add(rg);
        list.sort(Comparator.comparingLong((Rg entry) -> entry.expires).thenComparingInt(entry -> entry.id));
    }

    private void flushHits() {
        for (Rg rg : list) {
            if (!rg.dirty) {
                continue;
            }
            try (Connection connection = database.open();
                 PreparedStatement update = connection.prepareStatement(
                         "UPDATE jserv_regexglines SET lastseen = ?, hits = ? WHERE id = ?")) {
                update.setLong(1, rg.lastSeen);
                update.setLong(2, rg.hitsSaved);
                update.setInt(3, rg.id);
                update.executeUpdate();
                rg.dirty = false;
            } catch (SQLException ex) {
                LOG.log(Level.WARNING, "Unable to save regexgline hit counts", ex);
                return;
            }
        }
    }

    private void deleteById(int id) {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement("DELETE FROM jserv_regexglines WHERE id = ?")) {
            statement.setInt(1, id);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to update regexgline storage", ex);
        }
    }

    private void log(P10User actor, String event, String details) {
        try (Connection connection = database.open();
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO jserv_regexgline_log (host, account, event, arg, ts) VALUES (?, ?, ?, ?, ?)")) {
            insert.setString(1, actor.nick() + "!" + actor.ident() + "@" + actor.host());
            insert.setString(2, actor.accountName());
            insert.setString(3, event);
            insert.setString(4, details);
            insert.setLong(5, Instant.now().getEpochSecond());
            insert.executeUpdate();
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to write the regexgline log", ex);
        }
    }
}
