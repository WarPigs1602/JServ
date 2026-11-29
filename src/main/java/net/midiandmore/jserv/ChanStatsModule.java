package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * CHANSTATS, CHANSEARCH, CHANNELHISTOGRAM, USERHISTOGRAM, EXPIRECHECK and CHANSTATSSAVE; ported from the
 * newserv chanstats module. Channel sizes are sampled every six minutes and kept for 14 days.
 */
final class ChanStatsModule implements OperServModule {
    private static final Logger LOG = Logger.getLogger(ChanStatsModule.class.getName());
    private static final int HISTORY_DAYS = 14;
    private static final int SAMPLE_HISTORY = 10;
    private static final long SAMPLE_INTERVAL = 360;
    private static final long SAVE_INTERVAL = 3600;
    private static final int EXPIRE_MIN = 4;
    private static final int MAX_TERMS = 10;
    private static final int MAX_MATCHES = 500;
    private static final int MAX_METRICS = 6;
    private static final double[] BOUNDS = {0, 1, 2, 3, 4, 5, 6, 8, 10, 15, 20, 25, 50, 75, 100, 150, 200, 250, 300,
        400, 500, 1000, 1000000};

    private static final class Stats {
        private final int[] lastDays = new int[HISTORY_DAYS];
        private final int[] lastDaySamples = new int[HISTORY_DAYS];
        private final int[] lastMax = new int[HISTORY_DAYS];
        private final int[] lastSamples = new int[SAMPLE_HISTORY];
        private int todaySamples;
        private int todayUsers;
        private int todayMax;
        private long lastSampled;
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("chanstats", OperServService.NO_OPER, 1,
                    "Usage: chanstats <#channel>\nShow usage statistics for a channel."),
            new Spec("channelhistogram", OperServService.NO_OPER, 13,
                    "Usage: channelhistogram <metrics>\nDisplay a histogram of network channel sizes.\n"
                            + "Valid metrics are: now, today, yesterday, days <daycount>, namelen, nick <nick>.\n"
                            + "Up to 6 metrics may be specified."),
            new Spec("userhistogram", OperServService.NO_OPER, 1,
                    "Usage: userhistogram [server]\nDisplay a user histogram of channel size."),
            new Spec("chansearch", OperServService.NO_OPER, 19,
                    "Usage: chansearch <search terms>\nSearches channels.\n"
                            + "Valid search terms are: name <mask>, exists, size <>=N, nick <nick>, namelen <>=N, "
                            + "keyed, secret, invite, moderated, modes <modes>.\n"
                            + "Terms can be inverted with !"),
            new Spec("expirecheck", OperServService.NO_DEVELOPER, 1,
                    "Usage: expirecheck <#channel>\nCheck if channel has too few users for services."),
            new Spec("chanstatssave", OperServService.NO_DEVELOPER, 1,
                    "Usage: chanstatssave\nForce a save of chanstats data."));

    private final Database database;
    private final Map<String, Stats> stats = new TreeMap<>();
    private final Map<String, String> names = new TreeMap<>();
    private final int[] lastDaySamples = new int[HISTORY_DAYS];
    private int todaySamples;
    private long lastSample;
    private long lastDay;
    private long lastSave;
    private long nextSample;
    private int sampleIndex = -1;
    private boolean upOneHour;

    ChanStatsModule(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_chanstats ("
                    + "channel_key VARCHAR(255) PRIMARY KEY, channel VARCHAR(255) NOT NULL, "
                    + "data VARCHAR(1024) NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_chanstats_global ("
                    + "id INTEGER PRIMARY KEY, data VARCHAR(512) NOT NULL)");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open channel statistics storage", ex);
        }
        long now = Instant.now().getEpochSecond();
        lastDay = now / 86400;
        load();
        if (lastSample > now) {
            LOG.warning("Last chanstats sample time is in the future; resampling immediately");
            nextSample = now;
        } else if (now < lastSample + SAMPLE_INTERVAL) {
            lastDay = lastSample / 86400;
            nextSample = lastSample + SAMPLE_INTERVAL;
        } else {
            if (lastSample / 86400 < lastDay) {
                rotate(null);
            }
            nextSample = now;
        }
        lastSave = now;
    }

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public void close() {
        save();
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "chanstats" -> args.length < 1 ? host.usage(context, actor, command)
                    : channelStats(host, context, actor, args[0]);
            case "channelhistogram" -> args.length < 1 ? host.usage(context, actor, command)
                    : channelHistogram(host, context, actor, args);
            case "userhistogram" -> userHistogram(host, context, actor, args);
            case "chansearch" -> args.length < 1 ? host.usage(context, actor, command)
                    : channelSearch(host, context, actor, args);
            case "expirecheck" -> args.length < 1 ? host.usage(context, actor, command)
                    : expireCheck(host, context, actor, args[0]);
            default -> {
                host.tell(context, actor, "Saving Chanstats..");
                save();
                host.tell(context, actor, "Chanstats saved");
                yield true;
            }
        };
    }

    // ------------------------------------------------------------------ sampling

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        if (now < nextSample) {
            return;
        }
        nextSample = now + SAMPLE_INTERVAL;
        sample(host, context, now);
    }

    private void sample(Host host, ServiceContext context, long now) {
        if (now / 86400 > lastDay) {
            rotate(context);
            lastDay = now / 86400;
        }
        todaySamples++;
        sampleIndex++;
        if (sampleIndex == SAMPLE_HISTORY) {
            sampleIndex = 0;
            upOneHour = true;
        }
        Set<String> seen = new HashSet<>();
        for (P10Channel channel : context.networkState().channels()) {
            String key = key(channel.name());
            seen.add(key);
            names.put(key, channel.name());
            Stats entry = stats.computeIfAbsent(key, ignored -> new Stats());
            update(entry, countUsers(host, context, channel), now, true);
        }
        for (Map.Entry<String, Stats> entry : stats.entrySet()) {
            if (!seen.contains(entry.getKey())) {
                update(entry.getValue(), 0, now, false);
            }
        }
        lastSample = now;
        if (now - lastSave > SAVE_INTERVAL) {
            save();
            lastSave = now;
        }
    }

    private void update(Stats entry, int users, long now, boolean exists) {
        if (exists) {
            entry.todaySamples++;
        }
        entry.lastSamples[sampleIndex] = users;
        entry.lastSampled = now;
        entry.todayUsers += users;
        entry.todayMax = Math.max(entry.todayMax, users);
    }

    /** Unique hosts on the channel, not counting services. */
    private static int countUsers(Host host, ServiceContext context, P10Channel channel) {
        Set<String> hosts = new HashSet<>();
        for (String numeric : channel.memberNumerics()) {
            P10User user = context.networkState().userByNumeric(numeric).orElse(null);
            if (user != null && !host.isService(context, user)) {
                hosts.add(user.host().toLowerCase(Locale.ROOT));
            }
        }
        return hosts.size();
    }

    private void rotate(ServiceContext context) {
        List<String> expired = new ArrayList<>();
        for (Map.Entry<String, Stats> entry : stats.entrySet()) {
            Stats value = entry.getValue();
            if (value.todaySamples == 0) {
                int total = 0;
                for (int days : value.lastDays) {
                    total += days;
                }
                if (total < 50) {
                    expired.add(entry.getKey());
                    continue;
                }
            }
            shift(value.lastDays);
            shift(value.lastDaySamples);
            shift(value.lastMax);
            value.lastDaySamples[0] = value.todaySamples;
            value.lastDays[0] = todaySamples == 0 ? 0 : (value.todayUsers * 10) / todaySamples;
            value.lastMax[0] = value.todayMax;
            value.todaySamples = 0;
            value.todayUsers = 0;
            value.todayMax = context == null ? 0 : context.networkState().channel(names.getOrDefault(entry.getKey(),
                    entry.getKey())).map(channel -> channel.memberNumerics().size()).orElse(0);
        }
        for (String key : expired) {
            stats.remove(key);
            names.remove(key);
        }
        shift(lastDaySamples);
        lastDaySamples[0] = todaySamples;
        todaySamples = 0;
    }

    private static void shift(int[] values) {
        System.arraycopy(values, 0, values, 1, values.length - 1);
    }

    // --------------------------------------------------------------- persistence

    private void save() {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (Statement delete = connection.createStatement();
                 PreparedStatement insert = connection.prepareStatement(
                         "INSERT INTO jserv_chanstats (channel_key, channel, data) VALUES (?, ?, ?)");
                 PreparedStatement global = connection.prepareStatement(
                         "INSERT INTO jserv_chanstats_global (id, data) VALUES (1, ?)")) {
                delete.executeUpdate("DELETE FROM jserv_chanstats");
                delete.executeUpdate("DELETE FROM jserv_chanstats_global");
                StringBuilder header = new StringBuilder(lastSample + " " + todaySamples);
                for (int samples : lastDaySamples) {
                    header.append(' ').append(samples);
                }
                global.setString(1, header.toString());
                global.executeUpdate();
                for (Map.Entry<String, Stats> entry : stats.entrySet()) {
                    Stats value = entry.getValue();
                    StringBuilder data = new StringBuilder(value.lastSampled + " " + value.todaySamples + " "
                            + value.todayUsers + " " + value.todayMax);
                    for (int day = 0; day < HISTORY_DAYS; day++) {
                        data.append(' ').append(value.lastDays[day]).append(' ').append(value.lastDaySamples[day])
                                .append(' ').append(value.lastMax[day]);
                    }
                    insert.setString(1, entry.getKey());
                    insert.setString(2, names.getOrDefault(entry.getKey(), entry.getKey()));
                    insert.setString(3, data.toString());
                    insert.addBatch();
                }
                insert.executeBatch();
                connection.commit();
            } catch (SQLException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to save channel statistics", ex);
        }
    }

    private void load() {
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT data FROM jserv_chanstats_global WHERE id = 1")) {
                if (!rows.next()) {
                    return;
                }
                String[] parts = rows.getString(1).trim().split("\\s+");
                if (parts.length != HISTORY_DAYS + 2) {
                    LOG.warning("Corrupt channel statistics header");
                    return;
                }
                lastSample = Long.parseLong(parts[0]);
                todaySamples = Integer.parseInt(parts[1]);
                for (int day = 0; day < HISTORY_DAYS; day++) {
                    lastDaySamples[day] = Integer.parseInt(parts[day + 2]);
                }
            }
            try (ResultSet rows = statement.executeQuery("SELECT channel_key, channel, data FROM jserv_chanstats")) {
                while (rows.next()) {
                    String[] parts = rows.getString(3).trim().split("\\s+");
                    if (parts.length != 4 + HISTORY_DAYS * 3) {
                        LOG.warning("Corrupt channel statistics line");
                        continue;
                    }
                    Stats value = new Stats();
                    value.lastSampled = Long.parseLong(parts[0]);
                    value.todaySamples = Integer.parseInt(parts[1]);
                    value.todayUsers = Integer.parseInt(parts[2]);
                    value.todayMax = Integer.parseInt(parts[3]);
                    for (int day = 0; day < HISTORY_DAYS; day++) {
                        value.lastDays[day] = Integer.parseInt(parts[4 + day * 3]);
                        value.lastDaySamples[day] = Integer.parseInt(parts[5 + day * 3]);
                        value.lastMax[day] = Integer.parseInt(parts[6 + day * 3]);
                    }
                    stats.put(rows.getString(1), value);
                    names.put(rows.getString(1), rows.getString(2));
                }
            }
        } catch (SQLException | NumberFormatException ex) {
            LOG.log(Level.WARNING, "Unable to load channel statistics", ex);
            stats.clear();
            names.clear();
        }
    }

    // ------------------------------------------------------------------ commands

    private boolean channelStats(Host host, ServiceContext context, P10User actor, String channelName) {
        Stats entry = stats.get(key(channelName));
        if (entry == null) {
            host.tell(context, actor, "Can't find any stats for " + channelName + ".");
            return false;
        }
        host.tell(context, actor, "Statistics for channel " + names.getOrDefault(key(channelName), channelName) + ":");
        if (!upOneHour) {
            host.tell(context, actor, "  [Service up <1hour, can't report last hour stats]");
        } else {
            int total = 0;
            int empty = 0;
            for (int samples : entry.lastSamples) {
                total += samples;
                if (samples == 0) {
                    empty++;
                }
            }
            host.tell(context, actor, line("Last hour     ", (double) total / SAMPLE_HISTORY,
                    (double) empty / SAMPLE_HISTORY * 100, -1));
        }
        host.tell(context, actor, line("Today so far  ", ratio(entry.todayUsers, todaySamples),
                ratio(todaySamples - entry.todaySamples, todaySamples) * 100, entry.todayMax));
        int max = entry.lastMax[0];
        host.tell(context, actor, line("Yesterday     ", entry.lastDays[0] / 10.0,
                ratio(lastDaySamples[0] - entry.lastDaySamples[0], lastDaySamples[0]) * 100, max));
        int days = 0;
        int samples = 0;
        int globalSamples = 0;
        for (int day = 0; day < 14; day++) {
            days += entry.lastDays[day];
            samples += entry.lastDaySamples[day];
            globalSamples += lastDaySamples[day];
            max = Math.max(max, entry.lastMax[day]);
            if (day == 6) {
                host.tell(context, actor, line("7-day average ", days / 70.0,
                        ratio((globalSamples - samples) * 100, globalSamples), max));
            }
        }
        host.tell(context, actor, line("14-day average", days / 140.0,
                ratio((globalSamples - samples) * 100, globalSamples), max));
        return true;
    }

    private static String line(String label, double average, double emptyPercent, int max) {
        return String.format(Locale.ROOT, "  %s: %6.1f average users, empty %5.1f%% of the time%s", label, average,
                emptyPercent, max < 0 ? "" : String.format(Locale.ROOT, ", %4d max", max));
    }

    private static double ratio(long numerator, long denominator) {
        return denominator == 0 ? 0 : (double) numerator / denominator;
    }

    private boolean expireCheck(Host host, ServiceContext context, P10User actor, String channelName) {
        Stats entry = stats.get(key(channelName));
        boolean keep = entry != null && entry.todayMax >= EXPIRE_MIN;
        if (entry != null && !keep) {
            for (int max : entry.lastMax) {
                if (max >= EXPIRE_MIN) {
                    keep = true;
                    break;
                }
            }
        }
        host.tell(context, actor, (keep ? "OK " : "delchan ") + channelName);
        return true;
    }

    private boolean userHistogram(Host host, ServiceContext context, P10User actor, String[] args) {
        P10Server server = null;
        if (args.length > 0) {
            server = context.networkState().serverByName(args[0]).orElse(null);
            if (server == null) {
                host.tell(context, actor, "Can't find server " + args[0]);
                return false;
            }
        }
        Map<String, Integer> channelCounts = new java.util.HashMap<>();
        for (P10Channel channel : context.networkState().channels()) {
            for (String numeric : channel.memberNumerics()) {
                channelCounts.merge(numeric, 1, Integer::sum);
            }
        }
        int[] histogram = new int[21];
        int[] serverHistogram = new int[21];
        int top = 0;
        int serverTop = 0;
        for (P10User user : context.networkState().users()) {
            int channels = channelCounts.getOrDefault(user.numeric(), 0);
            if (channels <= 20) {
                histogram[channels]++;
                top++;
                if (server != null && user.serverNumeric().equals(server.numeric())) {
                    serverHistogram[channels]++;
                    serverTop++;
                }
            }
        }
        int total = top;
        int serverTotal = serverTop;
        long weighted = 0;
        long serverWeighted = 0;
        host.tell(context, actor, "Size Count    %ge Count+ " + (server != null ? server.name() : ""));
        for (int size = 0; size <= 20; size++) {
            String row = String.format(Locale.ROOT, "%4d %6d %4.1f%% %6d", size, histogram[size],
                    100.0 * ratio(histogram[size], total), top);
            if (server != null) {
                row += String.format(Locale.ROOT, " %6d %4.1f%% %6d", serverHistogram[size],
                        100.0 * ratio(serverHistogram[size], serverTotal), serverTop);
                serverTop -= serverHistogram[size];
                serverWeighted += (long) size * serverHistogram[size];
            }
            host.tell(context, actor, row);
            weighted += (long) size * histogram[size];
            top -= histogram[size];
        }
        host.tell(context, actor, String.format(Locale.ROOT, "Average channel count (all users): %.2f",
                ratio(weighted, total)));
        if (server != null) {
            host.tell(context, actor, String.format(Locale.ROOT, "Average channel count (%s): %.2f", server.name(),
                    ratio(serverWeighted, serverTotal)));
        }
        return true;
    }

    private boolean channelHistogram(Host host, ServiceContext context, P10User actor, String[] args) {
        List<int[]> data = new ArrayList<>();
        StringBuilder header = new StringBuilder();
        for (int index = 0; index < args.length; index++) {
            if (data.size() >= MAX_METRICS) {
                host.tell(context, actor, "Up to " + MAX_METRICS + " metrics may be specified.");
                return false;
            }
            switch (args[index].toLowerCase(Locale.ROOT)) {
                case "now" -> {
                    data.add(histogramNow(context, null));
                    header.append("Current Chans ");
                }
                case "today" -> {
                    data.add(histogramAverage(1, 0));
                    header.append("Today Average ");
                }
                case "yesterday" -> {
                    data.add(histogramAverage(1, 1));
                    header.append("Yesterday Avg ");
                }
                case "namelen" -> {
                    data.add(histogramNameLength(context));
                    header.append("Name Length   ");
                }
                case "days" -> {
                    if (index + 1 >= args.length) {
                        host.tell(context, actor, "'days' metric requires a numeric argument.");
                        return false;
                    }
                    int days;
                    try {
                        days = Integer.parseInt(args[++index]);
                    } catch (NumberFormatException ex) {
                        days = 0;
                    }
                    if (days < 1 || days > HISTORY_DAYS) {
                        host.tell(context, actor, "Must specify a number of days between 1 and " + HISTORY_DAYS + ".");
                        return false;
                    }
                    data.add(histogramAverage(days, 1));
                    header.append(String.format(Locale.ROOT, "%2d Day Avg    ", days));
                }
                case "nick" -> {
                    if (index + 1 >= args.length) {
                        host.tell(context, actor, "'nick' metric requires a nickname argument.");
                        return false;
                    }
                    P10User target = context.networkState().userByNick(args[++index]).orElse(null);
                    if (target == null) {
                        host.tell(context, actor, "Couldn't find user " + args[index] + ".");
                        return false;
                    }
                    data.add(histogramNow(context, target));
                    header.append(String.format(Locale.ROOT, "w/%-11.11s ", target.nick()));
                }
                default -> {
                    host.tell(context, actor, "Unknown metric " + args[index] + ".");
                    return false;
                }
            }
        }
        host.tell(context, actor, "              " + header);
        host.tell(context, actor, "              " + "InRnge Range+ ".repeat(data.size()));
        for (int row = 0; row < BOUNDS.length - 1; row++) {
            StringBuilder text = new StringBuilder(row == BOUNDS.length - 2
                    ? String.format(Locale.ROOT, "%6.1f+       ", BOUNDS[row])
                    : String.format(Locale.ROOT, "%6.1f-%6.1f ", BOUNDS[row], BOUNDS[row + 1]));
            for (int[] histogram : data) {
                text.append(String.format(Locale.ROOT, "%6d %6d ", histogram[row] - histogram[row + 1],
                        histogram[row]));
            }
            host.tell(context, actor, text.toString());
        }
        return true;
    }

    private static int[] histogramNow(ServiceContext context, P10User member) {
        int[] data = new int[BOUNDS.length];
        for (P10Channel channel : context.networkState().channels()) {
            if (member == null || channel.memberNumerics().contains(member.numeric())) {
                bucket(data, channel.memberNumerics().size());
            }
        }
        return data;
    }

    /** Average sizes of the last {@code days} days; {@code skip} 0 means the current day only. */
    private int[] histogramAverage(int days, int skip) {
        int[] data = new int[BOUNDS.length];
        for (Stats entry : stats.values()) {
            double average;
            if (skip == 0) {
                average = ratio(entry.todayUsers, todaySamples);
            } else {
                int total = 0;
                for (int day = 0; day < days; day++) {
                    total += entry.lastDays[day];
                }
                average = total / (days * 10.0);
            }
            bucket(data, average);
        }
        return data;
    }

    private int[] histogramNameLength(ServiceContext context) {
        int[] data = new int[BOUNDS.length];
        Set<String> all = new LinkedHashSet<>(names.values());
        context.networkState().channels().forEach(channel -> all.add(channel.name()));
        all.forEach(name -> bucket(data, name.length()));
        return data;
    }

    private static void bucket(int[] data, double value) {
        for (int index = 0; index < BOUNDS.length; index++) {
            if (value >= BOUNDS[index]) {
                data[index]++;
            }
        }
    }

    // ---------------------------------------------------------------- chansearch

    private record Filter(String name, String argument, boolean invert) {
    }

    private boolean channelSearch(Host host, ServiceContext context, P10User actor, String[] args) {
        List<Filter> filters = new ArrayList<>();
        for (int index = 0; index < args.length && filters.size() < MAX_TERMS; index++) {
            boolean invert = args[index].startsWith("!");
            String name = (invert ? args[index].substring(1) : args[index]).toLowerCase(Locale.ROOT);
            int parameters = switch (name) {
                case "name", "nick", "size", "namelen", "modes" -> 1;
                case "exists", "keyed", "secret", "invite", "moderated" -> 0;
                default -> -1;
            };
            if (parameters < 0) {
                host.tell(context, actor, "Unrecognised search term: " + args[index]);
                return false;
            }
            if (args.length - index - 1 < parameters) {
                host.tell(context, actor, "Not enough arguments supplied for " + args[index]);
                return false;
            }
            filters.add(new Filter(name, parameters == 1 ? args[++index] : "", invert));
        }
        host.tell(context, actor, "The following channels match your criteria:");
        Map<String, P10Channel> live = new TreeMap<>();
        for (P10Channel channel : context.networkState().channels()) {
            live.put(key(channel.name()), channel);
        }
        Set<String> keys = new LinkedHashSet<>(live.keySet());
        keys.addAll(stats.keySet());
        int matched = 0;
        for (String key : keys) {
            P10Channel channel = live.get(key);
            String name = channel != null ? channel.name() : names.getOrDefault(key, key);
            boolean ok = true;
            for (Filter filter : filters) {
                if (test(context, filter, name, channel) == filter.invert()) {
                    ok = false;
                    break;
                }
            }
            if (!ok) {
                continue;
            }
            if (matched == MAX_MATCHES) {
                host.tell(context, actor, "--- More than " + MAX_MATCHES + " matches, truncating list.");
            }
            if (matched < MAX_MATCHES) {
                host.tell(context, actor, describe(host, context, name, channel));
            }
            matched++;
        }
        host.tell(context, actor, matched == 0 ? "--- No matches found."
                : "--- End of list: " + matched + " match(es).");
        return true;
    }

    private static boolean test(ServiceContext context, Filter filter, String name, P10Channel channel) {
        Predicate<Character> mode = flag -> channel != null && channel.modes().contains(flag);
        return switch (filter.name()) {
            case "name" -> GlineStore.glob(filter.argument()).matcher(name).matches();
            case "exists" -> channel != null;
            case "nick" -> channel != null && context.networkState().userByNick(filter.argument())
                    .map(user -> channel.memberNumerics().contains(user.numeric())).orElse(false);
            case "size" -> channel != null && compare(filter.argument(), channel.memberNumerics().size());
            case "namelen" -> compare(filter.argument(), name.length());
            case "keyed" -> mode.test('k');
            case "secret" -> mode.test('s');
            case "invite" -> mode.test('i');
            case "moderated" -> mode.test('m');
            default -> channel != null && channel.modes().equals(modeSet(filter.argument()));
        };
    }

    private static Set<Character> modeSet(String text) {
        Set<Character> modes = new HashSet<>();
        for (char flag : text.toCharArray()) {
            if (flag != '+') {
                modes.add(flag);
            }
        }
        return modes;
    }

    private static boolean compare(String comparison, int value) {
        if (comparison.length() < 2) {
            return false;
        }
        int limit;
        try {
            limit = Integer.parseInt(comparison.substring(1));
        } catch (NumberFormatException ex) {
            return false;
        }
        return switch (comparison.charAt(0)) {
            case '>' -> value > limit;
            case '<' -> value < limit;
            case '=' -> value == limit;
            default -> false;
        };
    }

    private static String describe(Host host, ServiceContext context, String name, P10Channel channel) {
        if (channel == null) {
            return "[      Channel currently empty       ] " + name;
        }
        int ops = 0;
        int voices = 0;
        int plain = 0;
        int opers = 0;
        int services = 0;
        for (String numeric : channel.memberNumerics()) {
            Set<Character> modes = channel.memberModes().getOrDefault(numeric, Set.of());
            if (modes.contains('o')) {
                ops++;
            } else if (modes.contains('v')) {
                voices++;
            } else {
                plain++;
            }
            P10User user = context.networkState().userByNumeric(numeric).orElse(null);
            if (user != null) {
                if (user.modes().contains('o')) {
                    opers++;
                }
                if (host.isService(context, user)) {
                    services++;
                }
            }
        }
        return String.format(Locale.ROOT, "[ %4dU %4d@ %4d+ %4d %4d* %4dk ] %s", channel.memberNumerics().size(), ops,
                voices, plain, opers, services, name);
    }

    private static String key(String channel) {
        return channel.toLowerCase(Locale.ROOT);
    }
}
