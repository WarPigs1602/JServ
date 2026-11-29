package net.midiandmore.jserv;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * CLONEHISTOGRAM, CHANHISTOGRAM, NSMHISTOGRAM, CHANPROFILES, LISTNUMERICS and LISTNOSIGNONUSERS; ported
 * from the newserv clonehistogram, nsmstats, chanprofile, numerictracker and signontracker modules.
 * NSMHISTOGRAM reports the JVM memory pools because JServ has no NSMalloc pools.
 */
final class NetworkStatsModule implements OperServModule {
    private static final int MAX_CLONES = 5;
    private static final int MAX_CHANS = 20;
    private static final int DEFAULT_PROFILES = 20;
    private static final int MAX_PROFILES = 100;
    private static final int MAX_PROFILE_USERS = 20;
    private static final int MAX_NO_SIGNON_DISPLAY = 100;
    private static final long NUMERIC_RESCAN_SECONDS = 300;
    private static final String P10_BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789[]";
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yy HH:mm 'GMT'").withZone(ZoneOffset.UTC);

    private static final List<Spec> COMMANDS = List.of(
            new Spec("clonehistogram", OperServService.NO_OPER, 1,
                    "Usage: clonehistogram <hostmask>\nShows the distribution of user clone counts of a given mask."),
            new Spec("chanhistogram", OperServService.NO_OPER, 1,
                    "Usage: chanhistogram\nShows the channel histogram."),
            new Spec("nsmhistogram", OperServService.NO_DEVELOPER, 1,
                    "Usage: nsmhistogram [pool id]\nDisplays JVM memory pool information; without a pool id all pools are listed."),
            new Spec("chanprofiles", OperServService.NO_DEVELOPER, 1,
                    "Usage: chanprofiles [count]\nDisplays the most common channel profiles.  count defaults to 20."),
            new Spec("listnumerics", OperServService.NO_OPER, 0,
                    "Usage: listnumerics\nLists all numeric-servername pairs ever seen by the service."),
            new Spec("listnosignonusers", OperServService.NO_DEVELOPER, 0,
                    "Usage: listnosignonusers\nShows users without a signed on timestamp."));

    private final Database database;
    private long nextNumericScan;

    NetworkStatsModule(Database database) {
        this.database = database;
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_numerics ("
                    + "numeric VARCHAR(2) NOT NULL, server_name VARCHAR(128) NOT NULL, last_seen BIGINT NOT NULL, "
                    + "PRIMARY KEY (numeric, server_name))");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open numeric tracker storage", ex);
        }
    }

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "clonehistogram" -> args.length < 1 ? host.usage(context, actor, command)
                    : cloneHistogram(host, context, actor, args[0]);
            case "chanhistogram" -> channelHistogram(host, context, actor);
            case "nsmhistogram" -> memoryPools(host, context, actor, command, args);
            case "chanprofiles" -> channelProfiles(host, context, actor, command, args);
            case "listnumerics" -> listNumerics(host, context, actor);
            default -> noSignon(host, context, actor);
        };
    }

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        if (event instanceof P10Event.ServerIntroduced introduced) {
            record(introduced.server(), Instant.now().getEpochSecond());
        } else if (event instanceof P10Event.ServerRemoved removed) {
            record(removed.server(), Instant.now().getEpochSecond());
        }
    }

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        if (now >= nextNumericScan) {
            nextNumericScan = now + NUMERIC_RESCAN_SECONDS;
            rescan(context, now);
        }
    }

    // --------------------------------------------------------------- histograms

    private static void histogramLine(Host host, ServiceContext context, P10User actor, int count, int amount,
            int total) {
        double percentage = total == 0 ? 0 : (double) amount / total * 100;
        String bar = percentage > 1 ? "#".repeat((int) (percentage / 2)) : "";
        host.tell(context, actor, String.format(Locale.ROOT, "%s%d %06.2f%% %s", count < 1 ? ">" : "=",
                Math.abs(count), percentage, bar));
    }

    private boolean cloneHistogram(Host host, ServiceContext context, P10User actor, String pattern) {
        var matcher = GlineStore.glob(pattern);
        Map<String, Integer> clones = new HashMap<>();
        for (P10User user : context.networkState().users()) {
            if (matcher.matcher(user.host()).matches()) {
                clones.merge(user.host().toLowerCase(Locale.ROOT), 1, Integer::sum);
            }
        }
        if (clones.isEmpty()) {
            host.tell(context, actor, "No hosts matched.");
        } else {
            int[] count = new int[MAX_CLONES + 1];
            int users = 0;
            for (int clonecount : clones.values()) {
                users += clonecount;
                count[clonecount > MAX_CLONES ? 0 : clonecount]++;
            }
            for (int index = 1; index <= MAX_CLONES; index++) {
                histogramLine(host, context, actor, index, count[index], clones.size());
            }
            histogramLine(host, context, actor, -MAX_CLONES, count[0], clones.size());
            host.tell(context, actor, clones.size() + " hosts/" + users + " users matched.");
        }
        host.tell(context, actor, "Done.");
        return true;
    }

    private boolean channelHistogram(Host host, ServiceContext context, P10User actor) {
        Map<String, Integer> channelCounts = channelCounts(context);
        int[] count = new int[MAX_CHANS + 2];
        int total = 0;
        for (P10User user : context.networkState().users()) {
            total++;
            int channels = channelCounts.getOrDefault(user.numeric(), 0);
            count[channels > MAX_CHANS ? MAX_CHANS + 1 : channels]++;
        }
        for (int index = 1; index <= MAX_CHANS; index++) {
            histogramLine(host, context, actor, index, count[index], total);
        }
        histogramLine(host, context, actor, -(MAX_CHANS + 1), count[MAX_CHANS + 1], total);
        return true;
    }

    private static Map<String, Integer> channelCounts(ServiceContext context) {
        Map<String, Integer> counts = new HashMap<>();
        for (P10Channel channel : context.networkState().channels()) {
            for (String numeric : channel.memberNumerics()) {
                counts.merge(numeric, 1, Integer::sum);
            }
        }
        return counts;
    }

    // ------------------------------------------------------------ memory pools

    private boolean memoryPools(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans();
        if (args.length == 0) {
            for (int index = 0; index < pools.size(); index++) {
                host.tell(context, actor, poolLine(index, pools.get(index)));
            }
            return true;
        }
        int id;
        try {
            id = Integer.parseInt(args[0]);
        } catch (NumberFormatException ex) {
            return host.usage(context, actor, command);
        }
        if (id < 0 || id >= pools.size()) {
            host.tell(context, actor, "Bad pool id.");
            return false;
        }
        MemoryPoolMXBean pool = pools.get(id);
        host.tell(context, actor, poolLine(id, pool));
        MemoryUsage peak = pool.getPeakUsage();
        if (peak != null) {
            host.tell(context, actor, "Peak     : " + usage(peak));
        }
        MemoryUsage afterCollection = pool.getCollectionUsage();
        if (afterCollection != null) {
            host.tell(context, actor, "After GC : " + usage(afterCollection));
        }
        return true;
    }

    private static String poolLine(int id, MemoryPoolMXBean pool) {
        MemoryUsage current = pool.getUsage();
        return String.format(Locale.ROOT, "pool %2d (%s, %s): %s", id, pool.getName(), pool.getType(),
                current == null ? "unavailable" : usage(current));
    }

    private static String usage(MemoryUsage usage) {
        return usage.getUsed() / 1024 + "Kb used, " + usage.getCommitted() / 1024 + "Kb committed, "
                + (usage.getMax() < 0 ? "no limit" : usage.getMax() / 1024 + "Kb max");
    }

    // ------------------------------------------------------------ channel profiles

    private boolean channelProfiles(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        int wanted = DEFAULT_PROFILES;
        if (args.length > 0) {
            try {
                wanted = Integer.parseInt(args[0]);
            } catch (NumberFormatException ex) {
                return host.usage(context, actor, command);
            }
            if (wanted < 1 || wanted > MAX_PROFILES) {
                host.tell(context, actor, "The count must be between 1 and " + MAX_PROFILES + ".");
                return false;
            }
        }
        Map<String, Set<String>> channelsOfUser = new HashMap<>();
        for (P10Channel channel : context.networkState().channels()) {
            for (String numeric : channel.memberNumerics()) {
                channelsOfUser.computeIfAbsent(numeric, key -> new java.util.TreeSet<>()).add(channel.name());
            }
        }
        Map<String, List<P10User>> profiles = new HashMap<>();
        for (P10User user : context.networkState().users()) {
            String profile = String.join(" ", channelsOfUser.getOrDefault(user.numeric(), Set.of()));
            profiles.computeIfAbsent(profile, key -> new ArrayList<>()).add(user);
        }
        List<Map.Entry<String, List<P10User>>> sorted = new ArrayList<>(profiles.entrySet());
        sorted.sort(Comparator.<Map.Entry<String, List<P10User>>>comparingInt(entry -> entry.getValue().size())
                .reversed().thenComparing(Map.Entry::getKey));
        host.tell(context, actor, "Top " + wanted + " channel profiles (" + profiles.size() + " total):");
        for (int index = 0; index < Math.min(wanted, sorted.size()); index++) {
            Map.Entry<String, List<P10User>> entry = sorted.get(index);
            host.tell(context, actor, "============================================================");
            List<P10User> users = entry.getValue();
            if (entry.getKey().isEmpty()) {
                host.tell(context, actor, "(no channels): " + users.size() + " users");
                continue;
            }
            host.tell(context, actor, "Channels (" + entry.getKey().split(" ").length + "):");
            for (String line : wrap(entry.getKey(), 80)) {
                host.tell(context, actor, " " + line);
            }
            host.tell(context, actor, "Users (" + users.size() + "):");
            for (P10User user : users.subList(0, Math.min(MAX_PROFILE_USERS, users.size()))) {
                host.tell(context, actor, host.describe(user) + " (" + user.realName() + ")");
            }
            if (users.size() > MAX_PROFILE_USERS) {
                host.tell(context, actor, "... and " + (users.size() - MAX_PROFILE_USERS) + " more.");
            }
        }
        host.tell(context, actor, "--- End of list.");
        return true;
    }

    private static List<String> wrap(String words, int width) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : words.split(" ")) {
            if (line.length() > 0 && line.length() + word.length() + 1 > width) {
                lines.add(line.toString());
                line.setLength(0);
            }
            line.append(line.length() == 0 ? "" : " ").append(word);
        }
        if (line.length() > 0) {
            lines.add(line.toString());
        }
        return lines;
    }

    // ---------------------------------------------------------- numeric tracker

    private boolean listNumerics(Host host, ServiceContext context, P10User actor) {
        rescan(context, Instant.now().getEpochSecond());
        host.tell(context, actor, String.format("%s %4s %-50s %s", "nn", "NNNN", "Server name", "Last seen"));
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT numeric, server_name, last_seen FROM jserv_numerics "
                             + "ORDER BY last_seen ASC, numeric, server_name");
             ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                String numeric = rows.getString(1);
                host.tell(context, actor, String.format(" %s %4d %-50s %s", numeric, numericValue(numeric),
                        rows.getString(2), TIME_FORMAT.format(Instant.ofEpochSecond(rows.getLong(3)))));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read tracked numerics", ex);
        }
        host.tell(context, actor, "End of listing.");
        return true;
    }

    private void rescan(ServiceContext context, long now) {
        for (P10Server server : context.networkState().servers()) {
            record(server, now);
        }
    }

    private void record(P10Server server, long now) {
        if (server.numeric().length() != 2) {
            return;
        }
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (PreparedStatement delete = connection.prepareStatement(
                         "DELETE FROM jserv_numerics WHERE numeric = ? AND server_name = ?");
                 PreparedStatement insert = connection.prepareStatement(
                         "INSERT INTO jserv_numerics (numeric, server_name, last_seen) VALUES (?, ?, ?)")) {
                delete.setString(1, server.numeric());
                delete.setString(2, server.name());
                delete.executeUpdate();
                insert.setString(1, server.numeric());
                insert.setString(2, server.name());
                insert.setLong(3, now);
                insert.executeUpdate();
                connection.commit();
            } catch (SQLException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to track server numeric", ex);
        }
    }

    private static int numericValue(String numeric) {
        int value = 0;
        for (char digit : numeric.toCharArray()) {
            value = value * 64 + Math.max(0, P10_BASE64.indexOf(digit));
        }
        return value;
    }

    // ------------------------------------------------------------ sign-on tracker

    private boolean noSignon(Host host, ServiceContext context, P10User actor) {
        int found = 0;
        int displayed = 0;
        for (P10User user : new TreeMap<String, P10User>(nickIndex(context)).values()) {
            if (!host.isService(context, user) && user.signonTimestamp() <= 0) {
                if (found++ < MAX_NO_SIGNON_DISPLAY) {
                    host.tell(context, actor, user.nick());
                    displayed++;
                }
            }
        }
        host.tell(context, actor, "Done, " + found + " entries (" + displayed + " displayed).");
        return true;
    }

    private static Map<String, P10User> nickIndex(ServiceContext context) {
        Map<String, P10User> index = new HashMap<>();
        for (P10User user : context.networkState().users()) {
            index.put(user.nick().toLowerCase(Locale.ROOT), user);
        }
        return index;
    }
}
