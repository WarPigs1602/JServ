package net.midiandmore.jserv;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class SpamScanService implements P10Service {
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("VERSION", "VERSION", "Show the service version and build date/time (UTC)."),
            new ServiceCommandHelp.Command("ADDCHAN", "ADDCHAN <#channel>",
                    "Add a channel to spam monitoring; requires SpamScan privilege."),
            new ServiceCommandHelp.Command("DELCHAN", "DELCHAN <#channel>",
                    "Remove a channel from spam monitoring; requires SpamScan privilege."),
            new ServiceCommandHelp.Command("BADWORD", "BADWORD <ADD|DELETE|LIST|GLINEADD|GLINEDELETE|GLINELIST> [<word>]",
                    "Manage spam and G-Line word lists; requires SpamScan privilege."),
            new ServiceCommandHelp.Command("SCORE", "SCORE <nick>",
                    "Show a user's current spam score; requires SpamScan privilege."));
    private static final Logger LOG = Logger.getLogger(SpamScanService.class.getName());
    private static final String BUILD_DATE = loadBuildDate();
    private static final String ANTIKNOCKER_REGEX =
            "^(st|sn|cr|pl|pr|fr|fl|qu|br|gr|sh|sk|tr|kl|wr|bl|[bcdfgklmnprstvwz])"
                    + "([aeiou][aeiou][bcdfgklmnprstvwz])"
                    + "(ed|est|er|le|ly|y|ies|iest|ian|ion|est|ing|led|inger?|[abcdfgklmnprstvwz])$";
    private static String loadBuildDate() {
        try (InputStream input = SpamScanService.class.getClassLoader().getResourceAsStream("build.properties")) {
            if (input != null) {
                Properties properties = new Properties();
                properties.load(input);
                return properties.getProperty("build.date", "unknown");
            }
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not load build.properties", ex);
        }
        return "unknown";
    }

    private final ServiceDefinition definition;
    private final SpamDatabase database;
    private final GlineStore glines;
    private final SpamRules rules;
    private final Map<String, SpamUser> users = new HashMap<>();
    private final Map<String, ChannelState> channels = new HashMap<>();
    private final ExecutorService blacklistExecutor;
    private boolean burstComplete;
    private boolean joinedConfiguredChannels;

    private static final class SpamUser {
        private String nick;
        private String account;
        private final String host;
        private final String ip;
        private String lastLine = "";
        private int flood;
        private int spamScore;
        private int kickCount;
        private long lastScoreDecay = now();
        private long lastFloodDecay = lastScoreDecay;

        private SpamUser(String nick, String account, String host, String ip) {
            this.nick = nick;
            this.account = account == null ? "" : account;
            this.host = host;
            this.ip = ip;
        }
    }

    private static final class ChannelState {
        private final Map<String, Long> joined = new HashMap<>();
        private final Set<String> operators = new HashSet<>();
        private final Set<String> voiced = new HashSet<>();
        private Set<Character> modes = Set.of();

        private boolean moderated() {
            return modes.contains('m');
        }
    }

    public SpamScanService(ServiceDefinition definition) {
        this(definition, null);
    }

    public SpamScanService(ServiceDefinition definition, Database centralDatabase) {
        this.definition = definition;
        SpamRules loadedRules;
        try {
            loadedRules = new SpamRules(definition.options());
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not load SpamScan rules", ex);
            loadedRules = null;
        }
        rules = loadedRules;

        SpamDatabase openedDatabase = null;
        if (centralDatabase != null) {
            try {
                openedDatabase = new SpamDatabase(centralDatabase, new ChanServStore(centralDatabase));
            } catch (SQLException ex) {
                LOG.log(Level.WARNING, "Could not open SpamScan database", ex);
            }
        }
        database = openedDatabase;
        glines = centralDatabase == null ? null : GlineStore.shared(centralDatabase);
        blacklistExecutor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "spamscan-dnsbl");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public synchronized void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        if (!burstComplete) {
            return;
        }
        SpamUser user = users.get(sourceNumeric);
        if (user == null) {
            P10User networkUser = context.networkState().userByNumeric(sourceNumeric).orElse(null);
            if (networkUser == null) {
                return;
            }
            user = introduceUser(context, networkUser);
            if (user == null) {
                return;
            }
        }
        handleCommand(context, sourceNumeric, message, user);
    }

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.ServerLinked) {
            burstComplete = true;
            joinConfiguredChannels(context);
        } else if (event instanceof P10Event.UserIntroduced introduced) {
            introduceUser(context, introduced.user());
        } else if (event instanceof P10Event.NickChanged changed) {
            SpamUser user = users.get(changed.current().numeric());
            if (user != null) {
                user.nick = changed.current().nick();
            }
        } else if (event instanceof P10Event.UserAccountChanged changed) {
            SpamUser user = users.get(changed.current().numeric());
            if (user != null) {
                user.account = changed.current().accountName();
            }
        } else if (event instanceof P10Event.UserRemoved removed) {
            users.remove(removed.user().numeric());
            for (P10Channel channel : removed.channels()) {
                leave(removed.user().numeric(), channel.name());
            }
        } else if (event instanceof P10Event.ChannelCreated created) {
            syncChannel(created.channel(), false, created.creator().numeric(), 0);
        } else if (event instanceof P10Event.ChannelBurst burst) {
            syncChannel(burst.channel(), true, "", 0);
        } else if (event instanceof P10Event.ChannelModesChanged changed) {
            syncChannel(changed.channel(), false, "", 0);
        } else if (event instanceof P10Event.UserJoined joined) {
            syncChannel(joined.channel(), false, joined.user().numeric(), now());
        } else if (event instanceof P10Event.UserParted parted) {
            leave(parted.user().numeric(), parted.channel().name());
        } else if (event instanceof P10Event.UserKicked kicked) {
            leave(kicked.user().numeric(), kicked.channel().name());
        } else if (event instanceof P10Event.MessageReceived received && !received.notice()) {
            scanMessage(context, received.sourceNumeric(), received.target(), received.message());
        }
    }

    private SpamUser introduceUser(ServiceContext context, P10User networkUser) {
        String nick = networkUser.nick();
        String ident = networkUser.ident();
        if (antiKnocker(nick, ident)) {
            int id = database == null ? 0 : database.recordReason("Spambot!");
            String reason = id > 0
                    ? "Detected as Spambot, " + violationReference(context, id)
                    : "Detected as Spambot";
            sendService(context, "D " + networkUser.numeric() + " " + now() + " :" + reason);
            return null;
        }

        String host = networkUser.host();
        String ip = "";
        if (!networkUser.modes().contains('k')) {
            try {
                ip = InetAddress.getByName(host).getHostAddress();
            } catch (UnknownHostException ignored) {
                // Hostnames do not necessarily resolve to an address.
            }
        }
        SpamUser user = new SpamUser(nick, networkUser.accountName(), ident + "@" + host, ip);
        users.put(networkUser.numeric(), user);
        if (!ip.isBlank() && Boolean.parseBoolean(definition.options().getOrDefault("dnsbl", "true"))) {
            String address = ip;
            blacklistExecutor.submit(() -> checkBlacklist(context, address));
        }
        return user;
    }

    @Override
    public synchronized List<String> burstChannels() {
        if (database == null) {
            return List.of();
        }
        try {
            return List.copyOf(database.channels());
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Could not load monitored SpamScan channels", ex);
            return List.of();
        }
    }

    @Override
    public char burstChannelMode() {
        return 'o';
    }

    private void joinConfiguredChannels(ServiceContext context) {
        if (joinedConfiguredChannels || database == null) {
            return;
        }
        joinedConfiguredChannels = true;
        try {
            for (String channel : database.channels()) {
                joinChannel(context, channel);
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Could not load monitored SpamScan channels", ex);
        }
    }

    private void joinChannel(ServiceContext context, String channel) {
        context.joinChannel(channel);
        context.setChannelMemberMode(channel, context.serviceNumeric(), 'o', true);
    }

    private void syncChannel(P10Channel snapshot, boolean burst, String newMember, long newJoinTimestamp) {
        String name = key(snapshot.name());
        ChannelState state = channels.computeIfAbsent(name, ignored -> new ChannelState());
        if (burst) {
            state.joined.clear();
        }
        state.joined.keySet().removeIf(numeric -> !snapshot.memberNumerics().contains(numeric));
        for (String numeric : snapshot.memberNumerics()) {
            state.joined.putIfAbsent(numeric, numeric.equals(newMember) ? newJoinTimestamp : 0L);
        }
        state.operators.clear();
        state.voiced.clear();
        snapshot.memberModes().forEach((numeric, modes) -> {
            if (modes.contains('o')) {
                state.operators.add(numeric);
            }
            if (modes.contains('v')) {
                state.voiced.add(numeric);
            }
        });
        state.modes = Set.copyOf(snapshot.modes());
    }

    private void leave(String numeric, String channelName) {
        String name = key(channelName);
        ChannelState channel = channels.get(name);
        if (channel == null) {
            return;
        }
        channel.joined.remove(numeric);
        channel.operators.remove(numeric);
        channel.voiced.remove(numeric);
        if (channel.joined.isEmpty()) {
            channels.remove(name);
        }
    }

    private void scanMessage(ServiceContext context, String source, String target, String message) {
        String name = key(target);
        SpamUser user = users.get(source);
        ChannelState channel = channels.get(name);
        if (!burstComplete || user == null || channel == null
                || !channel.joined.containsKey(context.serviceNumeric())
                || !channel.joined.containsKey(source) || rules == null) {
            return;
        }
        if (privileged(user)) {
            return;
        }

        long timestamp = now();
        decay(user, timestamp);
        long joinedAt = channel.joined.get(source);
        boolean recent = joinedAt > 0 && timestamp - joinedAt < 60;
        boolean lax = database != null && database.isLax(name);
        if (lax && (!user.account.isBlank() || joinedAt == 0 || timestamp - joinedAt >= 300)) {
            return;
        }
        int threshold = (user.account.isBlank() ? 15 : 25) + (lax ? 10 : 0);
        if (joinedAt > 0 && timestamp - joinedAt < 300 && rules.hasHomoglyphs(message)) {
            user.spamScore += recent ? 10 : 5;
            if (user.spamScore >= threshold) {
                punish(context, source, user, name, channel, "Homoglyph spam");
            }
            return;
        }

        if (!user.lastLine.isBlank() && user.lastLine.equalsIgnoreCase(message)) {
            user.spamScore += recent ? 5 : 2;
            if (user.spamScore >= threshold) {
                punish(context, source, user, name, channel, "Repeating lines");
                return;
            }
        } else {
            user.lastLine = message;
        }

        user.flood++;
        user.spamScore += recent ? 3 : 1;
        if (user.spamScore >= threshold) {
            punish(context, source, user, name, channel, "Flooding");
            return;
        }

        String badword = rules.match(message, false);
        if (badword != null) {
            user.spamScore += recent ? 15 : 8;
            if (user.spamScore >= threshold) {
                punish(context, source, user, name, channel, "Badword: " + badword);
            }
            return;
        }
        String glineWord = rules.match(message, true);
        if (glineWord != null) {
            if (!user.ip.isBlank()) {
                gline(context, "*!*@" + user.ip, 86400, "Gline badword: " + glineWord);
            }
            punish(context, source, user, name, channel, "Gline badword: " + glineWord);
        }
    }

    private void decay(SpamUser user, long timestamp) {
        if (timestamp > user.lastScoreDecay) {
            long intervals = (timestamp - user.lastScoreDecay) / 10;
            user.spamScore = (int) Math.max(0, user.spamScore - intervals * 2);
            user.lastScoreDecay += intervals * 10;
        }
        if (timestamp > user.lastFloodDecay) {
            long intervals = (timestamp - user.lastFloodDecay) / 2;
            user.flood = (int) Math.max(0, user.flood - intervals);
            user.lastFloodDecay += intervals * 2;
        }
    }

    private void punish(ServiceContext context, String source, SpamUser user, String name,
            ChannelState channel, String reason) {
        int id = database == null ? 0 : database.recordReason(reason);
        user.kickCount++;
        if (user.kickCount >= 2 && !user.ip.isBlank()) {
            int at = user.host.indexOf('@');
            if (at >= 0) {
                gline(context, "*!*" + user.host.substring(0, at) + "@" + user.ip,
                        600, "Repeated violation: " + reason);
            }
            user.kickCount = 0;
        }
        if (channel.moderated() && channel.voiced.contains(source)) {
            context.setChannelMemberMode(name, source, 'v', false);
            channel.voiced.remove(source);
            if (id > 0 && violationLink(id) != null) {
                sendService(context, "O " + source + " :Network rules violation, "
                        + violationReference(context, id));
            }
        } else if (id > 0) {
            sendService(context, "D " + source + " " + now() + " :Network rules violation, "
                    + violationReference(context, id));
        } else {
            sendService(context, "D " + source + " " + now() + " :Network rules violation: " + reason);
        }
    }

    private String violationReference(ServiceContext context, int id) {
        String link = violationLink(id);
        return link == null ? "ID: " + id : "ID: " + id + " (" + link + ")";
    }

    private String violationLink(int id) {
        String template = definition.options().getOrDefault("violationUrl", "");
        if (!template.contains("{id}")) {
            return null;
        }
        String link = template.replace("{id}", Integer.toString(id));
        try {
            URI url = URI.create(link);
            if (("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getUserInfo() == null) {
                return link;
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    private void gline(ServiceContext context, String mask, int seconds, String reason) {
        int configured;
        try {
            configured = Integer.parseInt(definition.options().getOrDefault("glineDuration", ""));
        } catch (NumberFormatException ex) {
            configured = seconds;
        }
        int duration = configured > 0 ? configured : seconds;
        long now = now();
        if (glines != null) {
            GlineStore.Gline gline = new GlineStore.Gline(mask, "#" + context.serviceNick(), reason,
                    now + duration, now, true);
            GlineStore.Gline before = glines.find(mask);
            glines.put(gline);
            glines.commit("SpamScan G-Line on '" + mask + "' (" + reason + ")", List.of(gline),
                    java.util.Collections.singletonList(before), 0, 0, now);
        }
        context.sendRaw(context.serverNumeric() + " GL * +" + mask + " " + duration + " " + now + " :" + reason);
    }

    private boolean privileged(SpamUser user) {
        return database != null && !user.account.isBlank()
                && (database.flags(user.account) & (0x20 | 0x40 | 0x200)) != 0;
    }

    private void handleCommand(ServiceContext context, String source, String message, SpamUser user) {
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        String[] args = trimmed.split("\\s+");
        boolean privileged = privileged(user);
        String replyType = database != null && !user.account.isBlank()
                && (database.flags(user.account) & 0x4) != 0 ? "O" : "P";
        String command = args[0].toUpperCase(Locale.ROOT);
        if ("VERSION".equals(command)) {
            reply(context, source, replyType,
                    "SpamScan service 1.0-SNAPSHOT (MidiAndMore.Net) Build: " + BUILD_DATE);
        } else if ("HELP".equals(command) || "SHOWCOMMANDS".equals(command)) {
            List<ServiceCommandHelp.Command> available = privileged ? COMMANDS : COMMANDS.subList(0, 3);
            if ("HELP".equals(command) && args.length == 2) {
                if (available.stream().noneMatch(entry -> entry.name().equalsIgnoreCase(args[1]))) {
                    reply(context, source, replyType, "Unknown command, or access denied.");
                } else {
                    ServiceCommandHelp.help(context, source, "SpamScan", available, args[1]);
                }
            } else {
                ServiceCommandHelp.showCommands(context, source, "SpamScan", available);
            }
        } else if (("ADDCHAN".equals(command) || "DELCHAN".equals(command))
                && args.length == 2 && database != null && privileged) {
            String channel = key(args[1]);
            if (!channel.startsWith("#") && !channel.startsWith("&")) {
                reply(context, source, replyType, "Invalid channel.");
            } else if ("ADDCHAN".equals(command) && channels.containsKey(channel) && !database.isChannel(channel)) {
                database.addChannel(channel);
                joinChannel(context, channel);
                reply(context, source, replyType, "Added channel " + channel);
            } else if ("DELCHAN".equals(command) && database.isChannel(channel)) {
                database.removeChannel(channel);
                sendService(context, "L " + channel);
                reply(context, source, replyType, "Removed channel " + channel);
            } else {
                reply(context, source, replyType, "Channel is unavailable or already configured.");
            }
        } else if ("BADWORD".equals(command) && privileged && args.length >= 2 && rules != null) {
            String action = args[1].toUpperCase(Locale.ROOT);
            boolean gline = action.startsWith("GLINE");
            if ("LIST".equals(action) || "GLINELIST".equals(action)) {
                reply(context, source, replyType, gline ? "Gline badwords:" : "Badwords:");
                for (String word : rules.list(gline)) {
                    reply(context, source, replyType, word);
                }
            } else if (("ADD".equals(action) || "DELETE".equals(action)
                    || "GLINEADD".equals(action) || "GLINEDELETE".equals(action)) && args.length >= 3) {
                String word = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length));
                try {
                    boolean changed = action.endsWith("ADD") ? rules.add(word, gline) : rules.remove(word, gline);
                    reply(context, source, replyType, changed ? "Badword updated." : "Badword unchanged.");
                } catch (IOException ex) {
                    LOG.log(Level.WARNING, "Could not save SpamScan rules", ex);
                    reply(context, source, replyType, "Could not save badwords.");
                }
            } else {
                reply(context, source, replyType,
                        "BADWORD <ADD|DELETE|LIST|GLINEADD|GLINEDELETE|GLINELIST> [word]");
            }
        } else if ("SCORE".equals(command) && privileged && args.length == 2) {
            for (SpamUser target : users.values()) {
                if (target.nick.equalsIgnoreCase(args[1])) {
                    decay(target, now());
                    reply(context, source, replyType, "Spamscore for " + target.nick + ": " + target.spamScore);
                    return;
                }
            }
            reply(context, source, replyType, "User not found.");
        } else {
            reply(context, source, replyType, "Unknown command, or access denied.");
        }
    }

    private void reply(ServiceContext context, String source, String type, String message) {
        if ("O".equals(type)) {
            sendService(context, "O " + source + " :" + message);
        } else {
            context.reply(source, message);
        }
    }

    private void sendService(ServiceContext context, String command) {
        context.sendRaw(context.serviceNumeric() + " " + command);
    }

    private void checkBlacklist(ServiceContext context, String ip) {
        String reason = listingReason(ip, "dnsbl.dronebl.org", "DroneBL");
        if (reason == null) {
            reason = listingReason(ip, "rbl.efnetrbl.org", "EFnet RBL");
        }
        if (reason != null) {
            gline(context, "*!*@" + ip, 86400, reason);
        }
    }

    private String listingReason(String ip, String zone, String listName) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) {
            return null;
        }
        for (String part : parts) {
            try {
                int octet = Integer.parseInt(part);
                if (octet < 0 || octet > 255) {
                    return null;
                }
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        String query = parts[3] + "." + parts[2] + "." + parts[1] + "." + parts[0] + "." + zone;
        try {
            for (InetAddress result : InetAddress.getAllByName(query)) {
                byte[] address = result.getAddress();
                if (address.length == 4 && (address[0] & 0xff) == 127) {
                    int code = address[3] & 0xff;
                    return "%s: %s (code %d, %s)".formatted(
                            listName, listingType(zone, code), code, result.getHostAddress());
                }
            }
        } catch (UnknownHostException ignored) {
        }
        return null;
    }

    private String listingType(String zone, int code) {
        if ("rbl.efnetrbl.org".equals(zone)) {
            return switch (code) {
                case 1 -> "Open Proxy";
                case 2 -> "spamtrap666";
                case 3 -> "spamtrap50";
                case 4 -> "TOR";
                case 5 -> "Drones / Flooding";
                default -> "Unknown listing type";
            };
        }
        return switch (code) {
            case 2 -> "Sample";
            case 3 -> "IRC Drone";
            case 5 -> "Bottler";
            case 6 -> "Unknown spambot or drone";
            case 7 -> "DDOS Drone";
            case 8 -> "SOCKS Proxy";
            case 9 -> "HTTP Proxy";
            case 10 -> "ProxyChain";
            case 11 -> "Web Page Proxy";
            case 12 -> "Open DNS Resolver";
            case 13 -> "Brute force attackers";
            case 14 -> "Open Wingate Proxy";
            case 15 -> "Compromised router / gateway";
            case 16 -> "Autorooting worms";
            case 17 -> "Automatically determined botnet IPs";
            case 18 -> "DNS/MX type hostname detected on IRC";
            case 255 -> "Unknown";
            default -> "Unknown listing type";
        };
    }

    private boolean antiKnocker(String nick, String ident) {
        String comparedIdent = ident.startsWith("~") ? ident.substring(1) : ident;
        return !comparedIdent.equalsIgnoreCase(nick)
                && nick.matches(ANTIKNOCKER_REGEX) && comparedIdent.matches(ANTIKNOCKER_REGEX);
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }
}
