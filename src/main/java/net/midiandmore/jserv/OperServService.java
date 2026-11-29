package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Operator service; ported from the newserv control module (NOperserv): permission flags,
 * notice levels and the user, channel, kick/kill and broadcast commands. Module management
 * commands (insmod, rmmod, reload, rehash, relink, die) and GeoIP broadcasts have no JServ equivalent.
 */
final class OperServService implements P10Service {
    private static final Logger LOG = Logger.getLogger(OperServService.class.getName());
    // Command requirements, same bit layout as newserv's control.h.
    private static final int AUTHED = 0x001;
    private static final int OPERED = 0x002;
    private static final int ACCOUNT = 0x004 | AUTHED;
    private static final int STAFF = 0x010;
    private static final int TRUST = 0x020;
    private static final int OPER = 0x040;
    private static final int SEC = 0x080;
    private static final int DEVELOPER = 0x100;
    private static final int RELAY = 0x200;
    private static final int ALL_USER_FLAGS = STAFF | TRUST | OPER | SEC | DEVELOPER | RELAY;

    static final int NO_ANYONE = 0;
    static final int NO_OPERED = OPERED;
    static final int NO_OPER = OPERED | OPER | ACCOUNT;
    static final int NO_DEVELOPER = OPERED | DEVELOPER | ACCOUNT;
    static final int NO_STAFF = OPERED | STAFF | ACCOUNT;
    static final int NO_RELAY = RELAY | ACCOUNT;

    static final int NL_MANAGEMENT = 0x0001;
    static final int NL_TRUSTS = 0x0002;
    static final int NL_KICKKILLS = 0x0004;
    static final int NL_MISC = 0x0008;
    static final int NL_GLINES = 0x0010;
    static final int NL_HITS = 0x0020;
    static final int NL_CLONING = 0x0040;
    static final int NL_CLEARCHAN = 0x0080;
    static final int NL_FAKEUSERS = 0x0100;
    static final int NL_BROADCASTS = 0x0200;
    static final int NL_OPERATIONS = 0x0400;
    static final int NL_OPERING = 0x0800;
    static final int NL_NOTICES = 0x1000;
    static final int NL_ALL_COMMANDS = 0x2000;
    static final int NL_GLINES_AUTO = 0x4000;
    static final int NL_CLEANUP = 0x8000;
    static final int NL_ALL = NL_MANAGEMENT | NL_TRUSTS | NL_KICKKILLS | NL_MISC | NL_GLINES
            | NL_GLINES_AUTO | NL_HITS | NL_CLONING | NL_CLEARCHAN | NL_FAKEUSERS | NL_BROADCASTS
            | NL_OPERATIONS | NL_OPERING | NL_ALL_COMMANDS | NL_CLEANUP;
    static final int NL_OPER_FLAGS = NL_ALL & ~NL_ALL_COMMANDS;
    static final int NL_DEFAULT = NL_NOTICES;
    private static final int FIRST_USER_FLAGS = DEVELOPER | OPER | STAFF;

    private static final String USER_FLAG_CHARS = "otsSdY";
    private static final int[] USER_FLAG_BITS = {OPER, TRUST, STAFF, SEC, DEVELOPER, RELAY};
    private static final String NOTICE_FLAG_CHARS = "mtkIghcCfboOnAaG";
    private static final int[] NOTICE_FLAG_BITS = {NL_MANAGEMENT, NL_TRUSTS, NL_KICKKILLS, NL_MISC, NL_GLINES,
            NL_HITS, NL_CLONING, NL_CLEARCHAN, NL_FAKEUSERS, NL_BROADCASTS, NL_OPERATIONS, NL_OPERING,
            NL_NOTICES, NL_ALL_COMMANDS, NL_CLEANUP, NL_GLINES_AUTO};

    private static final int MAX_SEARCH_RESULTS = 500;
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yy HH:mm").withZone(ZoneId.systemDefault());

    private record OperUser(String account, int flags, int noticeLevel) {
    }

    private record Command(String name, int level, int maxParams, String help) {
    }

    private record FlagChange(boolean unknown, int result) {
    }

    private final Database database;
    private final GlineStore glines;
    private final JupeStore jupes;
    private final Map<String, OperUser> users = new ConcurrentHashMap<>();
    private final Map<String, Command> commands = new LinkedHashMap<>();
    private final long startedAt = Instant.now().getEpochSecond();
    private final List<OperServModule> modules = new ArrayList<>();
    private final Map<String, OperServModule> moduleCommands = new LinkedHashMap<>();
    private final List<ApiFunction> backendApiFunctions = new ArrayList<>();
    private final OperServModule.Host host = new ModuleHost();

    OperServService(Database database) {
        this(database, Map.of());
    }

    OperServService(Database database, Map<String, String> options) {
        this.database = database;
        this.glines = GlineStore.shared(database);
        this.jupes = new JupeStore(database);
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_operserv_users ("
                    + "account_key VARCHAR(64) PRIMARY KEY, account VARCHAR(64) NOT NULL, "
                    + "flags BIGINT NOT NULL DEFAULT 0, noticelevel BIGINT NOT NULL DEFAULT 0)");
            try (ResultSet rows = statement.executeQuery(
                    "SELECT account, flags, noticelevel FROM jserv_operserv_users")) {
                while (rows.next()) {
                    users.put(key(rows.getString(1)),
                            new OperUser(rows.getString(1), (int) rows.getLong(2), (int) rows.getLong(3)));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open OperServ storage", ex);
        }
        register("status", NO_DEVELOPER, 1, "Usage: status ?level?\nDisplays status information, increasing level gives more verbose information.");
        register("whois", NO_OPERED, 1, "Usage: whois <nickname|#account>\nDisplays information about the specified nickname or account.");
        register("listusers", NO_OPERED | ACCOUNT, 2, "Syntax: LISTUSERS\nLists all accounts.");
        register("channel", NO_OPER, 1, "Usage: channel <#channel>\nDisplays channel information.");
        register("showcommands", NO_ANYONE, 0, "Usage: showcommands\nShows all registered commands.");
        register("help", NO_ANYONE, 1, "Usage: HELP [command]\nShows the command list or detailed help for a command.");
        register("kill", NO_OPER, 2, "Usage: kill <nick> ?reason?\nKill specified user with given reason (or 'Killed').");
        register("kick", NO_OPER, 3, "Usage: kick <channel> <user> ?reason?\nKick a user from the given channel, with given reason (or 'Kicked').");
        register("spewchan", NO_OPER, 1, "Usage: spewchan <pattern>\nShows all channels which are matched by the given pattern.");
        register("spew", NO_OPER, 1, "Usage: spew <pattern>\nShows all users which are matched by the given nick!user@host pattern.");
        register("compare", NO_OPER, 255, "Usage: compare <nick1> <nick2> ... <nickn>\nShows channels shared by supplied nicknames\nUsage: compare <channel1> <channel2> ... <channeln>\nShows nicks that share the supplied channels");
        register("broadcast", NO_OPER, 1, "Usage: broadcast <text>\nSends a message to all users.");
        register("obroadcast", NO_OPER, 1, "Usage: obroadcast <text>\nSends a message to all IRC operators.");
        register("mbroadcast", NO_OPER, 2, "Usage: mbroadcast <mask> <text>\nSends a message to all users matching the mask.");
        register("sbroadcast", NO_OPER, 2, "Usage: sbroadcast <mask> <text>\nSends a message to all users on specific server(s).");
        register("gline", NO_OPER, 5, "Usage: gline ?flags? <mask> <duration> <reason>\nSets a gline. The mask may be user@host or nick!user@host (e.g. *!*@1.2.3.4).\nFlags can be one or more of:\n-f - bypass sanity checks\n-l - bypass hit limits\n-S - simulate who the glines would hit");
        register("block", NO_OPER, 5, "Usage: block ?flags? <nick> <duration> <reason>\nSets a gline using an appropriate mask given the user's nickname.\nFlags can be one or more of:\n-f - bypass sanity checks\n-l - bypass hit limits\n-S - simulate who the glines would hit");
        register("smartgline", NO_OPER, 5, "Usage: smartgline ?flags? <user@ip> <duration> <reason>\nSets a gline on a username and IP or CIDR range.\nFlags can be one or more of:\n-f - bypass sanity checks\n-l - bypass hit limits\n-S - simulate who the glines would hit");
        register("ungline", NO_OPER, 1, "Usage: ungline <mask>\nDeactivates a gline.");
        register("destroygline", NO_DEVELOPER, 1, "Usage: destroygline <mask>\nDestroys a gline.");
        register("clearchan", NO_OPER, 6, "Usage: clearchan ?flags? <#channel> <how> <duration> ?reason?\nClears a channel.\nhow can be one of:\nkick - Kicks users.\nkill - Kills users.\ngline - Glines non-authed users.\nglineall - Glines all users.\nDuration is only valid when glining users (give it after <how>). Reason defaults to \"Clearing channel.\".\nFlags can be one or more of:\n-f - bypass sanity checks\n-l - bypass hit limits\n-S - simulate");
        register("glstats", NO_OPER, 0, "Usage: glstats\nShows statistics about G-Lines.");
        register("glist", NO_OPER, 2, "Usage: glist [-flags] <mask>\nLists matching G-Lines.\nValid flags are:\n-c: Count G-Lines.\n-f: Find G-Lines active on <user@host>.\n-x: Find G-Lines matching <mask> exactly.\n-R: Find G-lines on realnames.\n-o: Search for glines by owner.\n-r: Search for glines by reason.\n-i: Include inactive glines.");
        register("glinelog", NO_OPER, 1, "Usage: glinelog ?id?\nShows information about previous gline transactions.");
        register("glineundo", NO_OPER, 1, "Usage: glineundo <id>\nUndoes a gline transaction.");
        register("syncglines", NO_DEVELOPER, 0, "Usage: syncglines\nSends all G-Lines to all other servers.");
        register("cleanupglines", NO_DEVELOPER, 0, "Usage: cleanupglines\nDestroys all deactivated G-Lines that were changed more than a week ago.");
        register("addjupe", NO_OPER, 3, "Usage: addjupe <servername> <duration> <reason>\nAdds and activates a server jupe for up to 7 days.");
        register("activatejupe", NO_OPER, 1, "Usage: activatejupe <servername>\nActivates a known server jupe.");
        register("deactivatejupe", NO_OPER, 1, "Usage: deactivatejupe <servername>\nDeactivates a known server jupe.");
        register("jupelist", NO_OPER, 0, "Usage: jupelist\nLists active and inactive server jupes.");
        register("hello", NO_OPERED | AUTHED, 1, "Syntax: HELLO ?nickname|#account?\nCreates an account on the service for the specified nick, or if one isn't specified, you.");
        register("userflags", ACCOUNT, 2, "Syntax: USERFLAGS <nickname|#account> ?modifications?\n"
                + " Views and modifies user permissions.\n"
                + " If no nickname or account is supplied, you are substituted for it.\n"
                + " If no flags are supplied, flags are just displayed instead of modified.\n"
                + " Flags:\n  +o: Operator\n  +s: Staff member\n  +S: Security team member\n"
                + "  +d: OperServ developer\n  +t: Trust queue worker\n  +Y: Relay");
        register("noticeflags", ACCOUNT, 1, "Syntax: NOTICEFLAGS ?(nickname|#account)|flags?\n"
                + " Views and modifies your own notice flags, and views those of other users.\n"
                + " Flags:\n  +m: Management (hello, userflags, noticeflags, deluser)\n  +t: Trusts\n"
                + "  +k: KICK/KILL commands\n  +g: GLINE commands\n  +G: automated gline messages\n"
                + "  +h: Shows when glines are set by code (hits)\n  +c: Clone information\n"
                + "  +C: CLEARCHAN command\n  +f: FAKEUSER commands\n  +b: BROADCAST commands\n"
                + "  +o: Operation commands\n  +O: /OPER\n  +I: Misc commands\n"
                + "  +a: Automated cleanup notices\n  +n: Sends notices instead of privmsgs\n"
                + "  +A: Every single command sent to the service (spammy)");
        register("deluser", NO_OPERED | ACCOUNT, 2, "Syntax: DELUSER <nickname|#account>\nDeletes the specified user.");
        register("trustgline", NO_OPER, 5, "Usage: trustgline ?flags? <#id|name> <user> <duration> <reason>\nSets a gline on the specified username for each host in the specified trust group. The username may contain wildcards.\nFlags can be one or more of:\n-f - bypass sanity checks\n-l - bypass hit limits\n-S - simulate who the glines would hit");
        register("trustungline", NO_OPER, 2, "Usage: trustungline <#id|name> <user>\nRemoves a gline that was previously set with trustgline.");
        register("loadglines", NO_DEVELOPER, 0, "Usage: loadglines\nForce load of glines.");
        register("saveglines", NO_DEVELOPER, 0, "Usage: saveglines\nForce save of glines.");
        registerModule(new RegexGlineModule(database, options));
        registerModule(new NickWatchModule());
        registerModule(new SplitListModule());
        registerModule(new FakeUsersModule(database));
        registerModule(new PatrolModule());
        registerModule(new RblModule(options));
        registerModule(new NetworkStatsModule(database));
        registerModule(new ChanStatsModule(database));
        registerModule(new WhowasModule(options));
        registerModule(new FunModule());
    }

    private void registerModule(OperServModule module) {
        modules.add(module);
        for (OperServModule.Spec spec : module.commands()) {
            register(spec.name(), spec.level(), spec.maxParams(), spec.help());
            moduleCommands.put(spec.name(), module);
        }
    }

    void registerCommandService(String serviceNick, P10Service service, Map<String, String> routes) {
        if (routes.isEmpty()) {
            return;
        }
        for (String command : routes.keySet()) {
            if (commands.containsKey(command.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        "OperServ command conflict while moving " + serviceNick + ": " + command);
            }
        }
        backendApiFunctions.addAll(service.apiFunctions());
        registerModule(new ForwardedServiceCommands(service, routes));
    }

    private final class ForwardedServiceCommands implements OperServModule {
        private final P10Service service;
        private final Map<String, String> routes;
        private final List<Spec> specs;

        private ForwardedServiceCommands(P10Service service, Map<String, String> routes) {
            this.service = service;
            this.routes = Map.copyOf(routes);
            this.specs = this.routes.keySet().stream()
                    .map(command -> new Spec(command, NO_ANYONE, 255,
                            "Usage: " + command.toUpperCase(Locale.ROOT) + " [arguments]"))
                    .toList();
        }

        @Override
        public List<Spec> commands() {
            return specs;
        }

        @Override
        public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
            String originalCommand = routes.get(command.name());
            String message = originalCommand + (args.length == 0 ? "" : " " + String.join(" ", args));
            service.onMessage(context, actor.numeric(), actor.nick(), message);
            return true;
        }

        @Override
        public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
            service.onNetworkEvent(context, event);
        }

        @Override
        public void onTimer(Host host, ServiceContext context) {
            service.onTimer(context);
        }

        @Override
        public void close() {
            service.close();
        }
    }

    @Override
    public List<ApiFunction> apiFunctions() {
        return List.copyOf(backendApiFunctions);
    }

    @Override
    public void onTimer(ServiceContext context) {
        for (OperServModule module : modules) {
            try {
                module.onTimer(host, context);
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "OperServ module " + module.getClass().getSimpleName()
                        + " failed during a timer callback", ex);
            }
        }
    }

    @Override
    public void close() {
        for (OperServModule module : modules) {
            try {
                module.close();
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "OperServ module " + module.getClass().getSimpleName()
                        + " failed to shut down", ex);
            }
        }
    }

    /** Gives the modules access to the OperServ output, notice levels and G-Line state. */
    private final class ModuleHost implements OperServModule.Host {
        @Override
        public void tell(ServiceContext context, P10User user, String text) {
            OperServService.this.tell(context, user, text);
        }

        @Override
        public void wall(ServiceContext context, int level, int noticeLevel, String text) {
            OperServService.this.wall(context, level, noticeLevel, text);
        }

        @Override
        public boolean usage(ServiceContext context, P10User user, OperServModule.Spec command) {
            tell(context, user, command.help().split("\n")[0]);
            return false;
        }

        @Override
        public GlineStore glines() {
            return glines;
        }

        @Override
        public void applyGline(ServiceContext context, GlineStore.Gline gline) {
            GlineStore.Gline before = glines.find(gline.mask());
            glines.put(gline);
            propagate(context, gline);
            glines.commit("auto G-Line", List.of(gline), java.util.Collections.singletonList(before), 0, 0,
                    Instant.now().getEpochSecond());
        }

        @Override
        public boolean isService(ServiceContext context, P10User user) {
            return OperServService.isService(context, user);
        }

        @Override
        public String describe(P10User user) {
            return new User(user).describe();
        }

        @Override
        public String formatTime(long seconds) {
            return OperServService.formatTime(seconds);
        }
    }

    private void register(String name, int level, int maxParams, String help) {
        commands.put(name, new Command(name, level, maxParams, help));
    }

    @Override
    public void onNetworkEvent(ServiceContext context, P10Event event) {
        for (OperServModule module : modules) {
            try {
                module.onNetworkEvent(host, context, event);
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "OperServ module " + module.getClass().getSimpleName()
                        + " failed to handle a network event", ex);
            }
        }
        if (event instanceof P10Event.ServerJupeReceived jupe) {
            long now = Instant.now().getEpochSecond();
            if (validJupeServer(jupe.server()) && validJupeReason(jupe.reason())
                    && jupe.durationSeconds() > 0
                    && jupe.durationSeconds() <= JupeStore.MAX_DURATION_SECONDS
                    && jupe.lastModified() > 0) {
                jupes.applyRemote(jupe.server(), jupe.reason(), now + jupe.durationSeconds(),
                        jupe.lastModified(), jupe.active(), now);
            } else {
                LOG.warning("Ignoring invalid replicated server jupe");
            }
        } else if (event instanceof P10Event.UserModesChanged changed
                && !changed.previous().modes().contains('o') && changed.current().modes().contains('o')) {
            User current = new User(changed.current());
            wall(context, NO_OPER, NL_OPERING, current.describe() + " is now an IRC Operator.");
        }
    }

    /** Thin wrapper so log lines can show nick!ident@host/account consistently. */
    private record User(P10User user) {
        String describe() {
            return user.nick() + "!" + user.ident() + "@" + user.host()
                    + (user.accountName().isBlank() ? "" : "/" + user.accountName());
        }
    }

    @Override
    public synchronized void onMessage(ServiceContext context, String sourceNumeric, String sourceNick,
            String message) {
        P10User user = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        if (user == null) {
            return;
        }
        String[] head = message.trim().split("\\s+", 2);
        if (head[0].isEmpty()) {
            return;
        }
        Command command = commands.get(head[0].toLowerCase(Locale.ROOT));
        if (command == null) {
            tell(context, user, "Unknown command.");
            return;
        }
        if (!permitted(command.level(), user)) {
            tell(context, user, "Sorry, this command is not available to you.");
            return;
        }
        String[] args = split(head.length > 1 ? head[1] : "", command.maxParams());
        OperServModule module = moduleCommands.get(command.name());
        if (module != null) {
            module.execute(host, context, user, moduleSpec(command), args);
            return;
        }
        boolean ok = switch (command.name()) {
            case "status" -> status(context, user, args);
            case "whois" -> whois(context, user, args);
            case "listusers" -> listUsers(context, user);
            case "channel" -> channel(context, user, args);
            case "showcommands" -> showCommands(context, user);
            case "help" -> help(context, user, args);
            case "kill" -> kill(context, user, args);
            case "kick" -> kick(context, user, args);
            case "spewchan" -> spewChannels(context, user, args);
            case "spew" -> spewUsers(context, user, args);
            case "compare" -> compare(context, user, args);
            case "broadcast" -> broadcast(context, user, args, "$*", "(Broadcast) ", "a broadcast");
            case "mbroadcast" -> args.length < 2 ? usage(context, user, command)
                    : broadcast(context, user, new String[] {args[1]}, "$@" + args[0], "(mBroadcast) ",
                            "an mbroadcast to " + args[0]);
            case "sbroadcast" -> args.length < 2 ? usage(context, user, command)
                    : broadcast(context, user, new String[] {args[1]}, "$" + args[0], "(sBroadcast) ",
                            "an sbroadcast to " + args[0]);
            case "obroadcast" -> operBroadcast(context, user, args);
            case "gline" -> gline(context, user, args);
            case "block" -> block(context, user, args);
            case "smartgline" -> smartGline(context, user, args);
            case "ungline" -> ungline(context, user, args);
            case "destroygline" -> destroyGline(context, user, args);
            case "clearchan" -> clearChannel(context, user, args);
            case "glstats" -> glineStats(context, user);
            case "glist" -> glist(context, user, args);
            case "glinelog" -> glineLog(context, user, args);
            case "glineundo" -> glineUndo(context, user, args);
            case "syncglines" -> syncGlines(context, user);
            case "cleanupglines" -> cleanupGlines(context, user);
            case "addjupe" -> addJupe(context, user, args);
            case "activatejupe" -> setJupeActive(context, user, args, true);
            case "deactivatejupe" -> setJupeActive(context, user, args, false);
            case "jupelist" -> jupeList(context, user);
            case "hello" -> hello(context, user, args);
            case "userflags" -> userFlags(context, user, args);
            case "noticeflags" -> noticeFlags(context, user, args);
            case "deluser" -> delUser(context, user, args);
            case "trustgline" -> trustGline(context, user, args);
            case "trustungline" -> trustUngline(context, user, args);
            case "loadglines" -> loadGlines(context, user);
            case "saveglines" -> saveGlines(context, user);
            default -> false;
        };
        if (!ok && isUsageError(command, args)) {
            usage(context, user, command);
        }
    }

    private static OperServModule.Spec moduleSpec(Command command) {
        return new OperServModule.Spec(command.name(), command.level(), command.maxParams(), command.help());
    }

    private static boolean isUsageError(Command command, String[] args) {
        return switch (command.name()) {
            case "kill", "whois", "channel", "spew", "spewchan", "broadcast", "obroadcast", "deluser",
                    "activatejupe", "deactivatejupe" ->
                    args.length < 1;
            case "kick" -> args.length < 2;
            case "compare" -> args.length < 2;
            case "addjupe" -> args.length < 3;
            case "trustungline" -> args.length < 2;
            default -> false;
        };
    }

    private boolean usage(ServiceContext context, P10User user, Command command) {
        tell(context, user, command.help().split("\n")[0]);
        return false;
    }

    // ---------------------------------------------------------------- commands

    private boolean status(ServiceContext context, P10User user, String[] args) {
        int level = 0;
        if (args.length > 0) {
            try {
                level = Integer.parseInt(args[0]);
            } catch (NumberFormatException ex) {
                return usage(context, user, commands.get("status"));
            }
        }
        P10NetworkState state = context.networkState();
        long opers = state.users().stream().filter(candidate -> candidate.modes().contains('o')).count();
        tell(context, user, "Server  : " + context.networkState().serverByNumeric(context.serverNumeric())
                .map(P10Server::name).orElse("?") + " (" + context.serverNumeric() + ")");
        tell(context, user, "Uptime  : " + RequestService.duration(Instant.now().getEpochSecond() - startedAt));
        tell(context, user, "Servers : " + state.servers().size());
        tell(context, user, "Users   : " + state.users().size() + " (" + opers + " opers)");
        tell(context, user, "Channels: " + state.channels().size());
        if (level > 0) {
            Runtime runtime = Runtime.getRuntime();
            tell(context, user, "Accounts: " + users.size() + " OperServ users");
            tell(context, user, "Memory  : " + (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
                    + " MiB used of " + runtime.maxMemory() / (1024 * 1024) + " MiB");
        }
        if (level > 1) {
            for (P10Server server : state.servers()) {
                tell(context, user, "Server  : " + server.name() + " (" + server.numeric() + ") "
                        + server.linkState() + " " + server.description());
            }
        }
        return true;
    }

    private boolean whois(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        String target = args[0];
        if (target.startsWith("*")) {
            target = "#" + target.substring(1);
        }
        if (target.startsWith("#")) {
            String account = target.substring(1);
            OperUser operUser = users.get(key(account));
            List<P10User> nicks = usersOfAccount(context, account);
            if (operUser == null && nicks.isEmpty()) {
                tell(context, actor, "Account not registered.");
                return true;
            }
            tell(context, actor, "Account   : " + (operUser != null ? operUser.account() : account));
            tell(context, actor, "Nicks     : " + (nicks.isEmpty() ? "(none online)"
                    : String.join(", ", nicks.stream().map(P10User::nick).toList())));
            tell(context, actor, "Flags     : " + (operUser == null ? "(user not known)"
                    : printFlags(operUser.flags(), USER_FLAG_CHARS, USER_FLAG_BITS)));
            return true;
        }
        P10User found = context.networkState().userByNick(target).orElse(null);
        if (found == null) {
            tell(context, actor, "Couldn't find that user.");
            return true;
        }
        tell(context, actor, "Nick      : " + found.nick() + " (" + found.numeric() + ")");
        tell(context, actor, "Hostmask  : " + found.nick() + "!" + found.ident() + "@" + found.host());
        tell(context, actor, "Realname  : " + found.realName());
        tell(context, actor, "Server    : " + context.networkState().serverByNumeric(found.serverNumeric())
                .map(P10Server::name).orElse(found.serverNumeric()));
        tell(context, actor, "Signon    : " + found.signonTimestamp() + " [" + formatTime(found.signonTimestamp()) + "]");
        tell(context, actor, "Modes     : +" + modeString(found.modes()));
        if (!found.awayMessage().isBlank()) {
            tell(context, actor, "Away      : " + found.awayMessage());
        }
        List<String> channels = new ArrayList<>();
        for (P10Channel channel : context.networkState().channels()) {
            if (channel.memberNumerics().contains(found.numeric())) {
                channels.add(prefix(channel.memberModes().getOrDefault(found.numeric(), Set.of()))
                        + channel.name());
            }
        }
        tell(context, actor, "Channels  : " + (channels.isEmpty() ? "(none)" : String.join(" ", channels)));
        for (OperServModule module : modules) {
            for (String line : module.whoisLines(found)) {
                tell(context, actor, line);
            }
        }
        if (!found.accountName().isBlank()) {
            tell(context, actor, "Account   : " + found.accountName());
            OperUser operUser = users.get(key(found.accountName()));
            tell(context, actor, "Flags     : " + (operUser == null ? "(user not known)"
                    : printFlags(operUser.flags(), USER_FLAG_CHARS, USER_FLAG_BITS)));
        }
        return true;
    }

    private boolean listUsers(ServiceContext context, P10User actor) {
        int count = 0;
        for (OperUser operUser : new TreeMap<>(users).values()) {
            if (count++ > 0) {
                tell(context, actor, "---");
            }
            List<P10User> nicks = usersOfAccount(context, operUser.account());
            tell(context, actor, "Account   : " + operUser.account());
            tell(context, actor, "Nicks     : " + (nicks.isEmpty() ? "(none online)"
                    : String.join(", ", nicks.stream().map(P10User::nick).toList())));
            tell(context, actor, "Flags     : " + printFlags(operUser.flags(), USER_FLAG_CHARS, USER_FLAG_BITS));
        }
        tell(context, actor, "--- Found " + count + " users.");
        return true;
    }

    private boolean channel(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        P10Channel channel = context.networkState().channel(args[0]).orElse(null);
        if (channel == null) {
            tell(context, actor, "Couldn't find channel: " + args[0]);
            return false;
        }
        tell(context, actor, "Channel : " + channel.name());
        tell(context, actor, "C-time  : " + channel.timestamp() + " [" + formatTime(channel.timestamp()) + "]");
        if (channel.topic().isBlank()) {
            tell(context, actor, "Topic   : (none)");
        } else {
            tell(context, actor, "Topic   : " + channel.topic());
            tell(context, actor, "T-time  : " + channel.topicTimestamp() + " ["
                    + formatTime(channel.topicTimestamp()) + "]");
        }
        StringBuilder modes = new StringBuilder("+").append(modeString(channel.modes()));
        for (char mode : new char[] {'l', 'k'}) {
            for (String value : channel.modeParameters().getOrDefault(mode, List.of())) {
                modes.append(' ').append(value);
            }
        }
        tell(context, actor, "Mode(s) : " + modes);
        Set<String> hosts = new HashSet<>();
        int ops = 0;
        int voiced = 0;
        List<String> entries = new ArrayList<>();
        for (String numeric : channel.memberNumerics()) {
            P10User member = context.networkState().userByNumeric(numeric).orElse(null);
            Set<Character> memberModes = channel.memberModes().getOrDefault(numeric, Set.of());
            if (member != null) {
                hosts.add(member.host().toLowerCase(Locale.ROOT));
            }
            if (memberModes.contains('o') || memberModes.contains('y') || memberModes.contains('q')
                    || memberModes.contains('a')) {
                ops++;
            } else if (memberModes.contains('v') || memberModes.contains('h')) {
                voiced++;
            }
            entries.add(prefix(memberModes) + (member == null ? numeric : member.nick()));
        }
        tell(context, actor, "Users   : " + channel.memberNumerics().size() + "; " + hosts.size() + " unique hosts");
        for (int i = 0; i < entries.size(); i += 4) {
            tell(context, actor, "Users   : " + String.join(" ", entries.subList(i, Math.min(i + 4, entries.size()))));
        }
        tell(context, actor, "Users   : Opped: " + ops + ", Voiced: " + voiced);
        return true;
    }

    private boolean showCommands(ServiceContext context, P10User actor) {
        List<ServiceCommandHelp.Command> available = new ArrayList<>();
        for (Command command : commands.values()) {
            if (permitted(command.level(), actor)) {
                String[] lines = command.help().split("\\n");
                String description = "No description available.";
                for (int i = 1; i < lines.length; i++) {
                    if (!lines[i].isBlank()
                            && !lines[i].regionMatches(true, 0, "Usage:", 0, 6)
                            && !lines[i].regionMatches(true, 0, "Syntax:", 0, 7)) {
                        description = lines[i].trim();
                        break;
                    }
                }
                available.add(new ServiceCommandHelp.Command(command.name(), "", description));
            }
        }
        ServiceCommandHelp.showCommands(context, actor.numeric(), "OperServ", available);
        return true;
    }

    private boolean help(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return showCommands(context, actor);
        }
        Command command = commands.get(args[0].toLowerCase(Locale.ROOT));
        if (command == null || !permitted(command.level(), actor)) {
            tell(context, actor, "Unknown command.");
            return false;
        }
        String[] lines = command.help().split("\\n");
        String usage = lines[0].replaceFirst("^(?:Usage|Syntax):\\s*", "");
        List<String> details = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            details.add(lines[i]);
        }
        ServiceCommandHelp.showCommandDetails(context, actor.numeric(), usage, details);
        return true;
    }

    private boolean kill(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        P10User target = context.networkState().userByNick(args[0]).orElse(null);
        if (target == null) {
            tell(context, actor, "Sorry, couldn't find that user.");
            return false;
        }
        String reason = args.length > 1 ? args[1] : "Killed";
        if (isService(context, target)) {
            tell(context, actor, "Sorry, cannot kill network services.");
            wall(context, NO_OPER, NL_KICKKILLS, new User(actor).describe() + " attempted to KILL service "
                    + new User(target).describe() + " (" + reason + ")");
            return false;
        }
        wall(context, NO_OPER, NL_KICKKILLS, new User(actor).describe() + " sent KILL for "
                + new User(target).describe() + " (" + reason + ")");
        context.killUser(target.numeric(), reason);
        tell(context, actor, "KILL sent.");
        return true;
    }

    private boolean kick(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 2) {
            return false;
        }
        P10Channel channel = context.networkState().channel(args[0]).orElse(null);
        if (channel == null) {
            tell(context, actor, "Couldn't find that channel.");
            return false;
        }
        P10User target = context.networkState().userByNick(args[1]).orElse(null);
        if (target == null) {
            tell(context, actor, "Sorry, couldn't find that user");
            return false;
        }
        if (isService(context, target)) {
            tell(context, actor, "Sorry, cannot kick network services.");
            return false;
        }
        if (!channel.memberNumerics().contains(target.numeric())) {
            tell(context, actor, target.nick() + " is not on " + channel.name() + ".");
            return false;
        }
        String reason = args.length > 2 ? args[2] : "Kicked";
        wall(context, NO_OPER, NL_KICKKILLS, new User(actor).describe() + " sent KICK for "
                + new User(target).describe() + " on " + channel.name() + " (" + reason + ")");
        context.kickUser(channel.name(), target.numeric(), reason);
        tell(context, actor, "KICK sent.");
        return true;
    }

    private boolean spewUsers(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        Pattern pattern = glob(args[0]);
        int count = 0;
        for (P10User candidate : context.networkState().users()) {
            if (!pattern.matcher(candidate.nick() + "!" + candidate.ident() + "@" + candidate.host()).matches()) {
                continue;
            }
            if (++count > MAX_SEARCH_RESULTS) {
                tell(context, actor, "--- More than " + MAX_SEARCH_RESULTS + " matches, output truncated.");
                return true;
            }
            tell(context, actor, candidate.nick() + "!" + candidate.ident() + "@" + candidate.host()
                    + " (" + candidate.realName() + ")"
                    + (candidate.accountName().isBlank() ? "" : " [" + candidate.accountName() + "]"));
        }
        tell(context, actor, "--- Found " + count + " matches.");
        return true;
    }

    private boolean spewChannels(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        Pattern pattern = glob(args[0]);
        int count = 0;
        for (P10Channel channel : context.networkState().channels()) {
            if (!pattern.matcher(channel.name()).matches()) {
                continue;
            }
            if (++count > MAX_SEARCH_RESULTS) {
                tell(context, actor, "--- More than " + MAX_SEARCH_RESULTS + " matches, output truncated.");
                return true;
            }
            tell(context, actor, channel.name() + " (" + channel.memberNumerics().size() + " users)");
        }
        tell(context, actor, "--- Found " + count + " matches.");
        return true;
    }

    private boolean compare(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 2) {
            return false;
        }
        P10NetworkState state = context.networkState();
        List<String> results = new ArrayList<>();
        if (args[0].startsWith("#")) {
            Set<String> common = null;
            for (String name : args) {
                P10Channel channel = state.channel(name).orElse(null);
                Set<String> members = channel == null ? Set.of() : channel.memberNumerics();
                if (common == null) {
                    common = new HashSet<>(members);
                } else {
                    common.retainAll(members);
                }
            }
            for (String numeric : common == null ? Set.<String>of() : common) {
                state.userByNumeric(numeric).ifPresent(member -> results.add(member.nick() + "!"
                        + member.ident() + "@" + member.host()));
            }
        } else {
            Set<String> common = null;
            for (String nick : args) {
                P10User member = state.userByNick(nick).orElse(null);
                Set<String> joined = new HashSet<>();
                if (member != null) {
                    for (P10Channel channel : state.channels()) {
                        if (channel.memberNumerics().contains(member.numeric())) {
                            joined.add(channel.name());
                        }
                    }
                }
                if (common == null) {
                    common = joined;
                } else {
                    common.retainAll(joined);
                }
            }
            results.addAll(common == null ? Set.<String>of() : common);
        }
        results.sort(Comparator.naturalOrder());
        results.stream().limit(MAX_SEARCH_RESULTS).forEach(line -> tell(context, actor, line));
        tell(context, actor, "--- Found " + results.size() + " matches.");
        return true;
    }

    private boolean broadcast(ServiceContext context, P10User actor, String[] args, String target,
            String label, String description) {
        if (args.length < 1 || args[0].isBlank()) {
            return false;
        }
        if (target.chars().anyMatch(character -> Character.isWhitespace(character) || Character.isISOControl(character))) {
            tell(context, actor, "Invalid broadcast mask.");
            return false;
        }
        wall(context, NO_OPER, NL_BROADCASTS, new User(actor).describe() + " sent " + description + ": " + args[0]);
        context.sendRaw(context.serviceNumeric() + " O " + target + " :" + label + args[0]);
        tell(context, actor, "Message broadcasted.");
        return true;
    }

    private boolean operBroadcast(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        wall(context, NO_OPER, NL_BROADCASTS, new User(actor).describe() + " sent an obroadcast: " + args[0]);
        for (P10User candidate : context.networkState().users()) {
            if (candidate.modes().contains('o') && !isService(context, candidate)) {
                context.sendRaw(context.serviceNumeric() + " O " + candidate.numeric() + " :(oBroadcast) " + args[0]);
            }
        }
        tell(context, actor, "Message obroadcasted.");
        return true;
    }

    // ------------------------------------------------------------ G-Lines

    private record GlineFlags(boolean force, boolean overrideLimit, boolean simulate, int offset) {
    }

    private GlineFlags glineFlags(ServiceContext context, P10User actor, String[] args, boolean allowChase) {
        if (args.length == 0 || !args[0].startsWith("-")) {
            return new GlineFlags(false, false, false, 0);
        }
        boolean force = false;
        boolean limit = false;
        boolean simulate = false;
        for (char flag : args[0].substring(1).toCharArray()) {
            switch (flag) {
                case 'f' -> force = true;
                case 'l' -> limit = true;
                case 'S' -> simulate = true;
                case 'c' -> {
                    if (!allowChase) {
                        tell(context, actor, "Invalid flag specified: c");
                        return null;
                    }
                }
                default -> {
                    tell(context, actor, "Invalid flag specified: " + flag);
                    return null;
                }
            }
        }
        return new GlineFlags(force, limit, simulate, 1);
    }

    private static String creator(P10User actor) {
        return "#" + actor.accountName();
    }

    private static String joinFrom(String[] args, int from) {
        return String.join(" ", java.util.Arrays.asList(args).subList(from, args.length));
    }

    private void propagate(ServiceContext context, GlineStore.Gline gline, String prefix) {
        long now = Instant.now().getEpochSecond();
        context.sendRaw(context.serverNumeric() + " GL * " + prefix + gline.mask() + " "
                + Math.max(1, gline.expire() - now) + " " + gline.lastmod() + " :" + gline.reason());
    }

    private void propagate(ServiceContext context, GlineStore.Gline gline) {
        propagate(context, gline, gline.activeAt(Instant.now().getEpochSecond()) ? "+" : "-");
    }

    private void glineTable(ServiceContext context, P10User actor, List<GlineStore.Gline> glines) {
        tell(context, actor, String.format("%-40s %-17s %-17s %-25s %s", "Mask", "Expiry", "Last modified",
                "Creator", "Reason"));
        for (GlineStore.Gline gline : glines) {
            tell(context, actor, String.format("%-40s %-17s %-17s %-25s %s", gline.mask(),
                    formatTime(gline.expire()), formatTime(gline.lastmod()), gline.creator(), gline.reason()));
        }
    }

    /** Checks, previews and commits a set of new G-Lines; returns the transaction id or -1. */
    private int submit(ServiceContext context, P10User actor, String comment, List<GlineStore.Gline> batch,
            GlineFlags flags) {
        P10NetworkState state = context.networkState();
        long now = Instant.now().getEpochSecond();
        int users = 0;
        int channels = 0;
        for (P10User candidate : state.users()) {
            if (!isService(context, candidate)
                    && batch.stream().anyMatch(gline -> GlineStore.matchesUser(gline, candidate))) {
                users++;
            }
        }
        for (GlineStore.Gline gline : batch) {
            channels += GlineStore.channelHits(gline, state.channels());
        }
        tell(context, actor, "Uncommitted G-Line transaction. Comment: " + comment);
        glineTable(context, actor, batch);
        tell(context, actor, "Hits: " + users + " users, " + channels + " channels.");
        if (!flags.overrideLimit()) {
            if (channels > GlineStore.MAX_CHANNEL_HITS) {
                tell(context, actor, "G-Lines would hit " + channels + " channels. Limit is "
                        + GlineStore.MAX_CHANNEL_HITS + ". Not setting G-Lines.");
                return -1;
            }
            if (users > GlineStore.MAX_USER_HITS) {
                tell(context, actor, "G-Lines would hit " + users + " users. Limit is "
                        + GlineStore.MAX_USER_HITS + ". Not setting G-Lines.");
                return -1;
            }
        }
        if (!flags.force()) {
            boolean good = true;
            for (GlineStore.Gline gline : batch) {
                String problem = GlineStore.sanityProblem(gline, now);
                if (problem != null) {
                    tell(context, actor, "Sanity check failed for G-Line on '" + gline.mask() + "': " + problem);
                    good = false;
                }
            }
            if (!good) {
                tell(context, actor, "G-Lines failed sanity checks. Not setting G-Lines.");
                return -1;
            }
        }
        if (flags.simulate()) {
            tell(context, actor, "Simulation complete. Not setting G-Lines.");
            return -1;
        }
        List<GlineStore.Gline> before = new ArrayList<>();
        for (GlineStore.Gline gline : batch) {
            before.add(glines.find(gline.mask()));
            glines.put(gline);
            propagate(context, gline);
        }
        GlineStore.Transaction transaction = glines.commit(comment, batch, before, users, channels, now);
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " " + comment + " (hits " + users
                + " users/" + channels + " channels)");
        tell(context, actor, "Done. G-Line transaction ID: " + transaction.id());
        return transaction.id();
    }

    private long glineDuration(ServiceContext context, P10User actor, String text) {
        long duration = GlineStore.parseDuration(text);
        if (duration <= 0) {
            tell(context, actor, "Invalid duration specified.");
        }
        return duration;
    }

    private boolean gline(ServiceContext context, P10User actor, String[] args) {
        GlineFlags flags = glineFlags(context, actor, args, false);
        if (flags == null) {
            return false;
        }
        int o = flags.offset();
        if (args.length < 3 + o) {
            return usage(context, actor, commands.get("gline"));
        }
        String mask = GlineStore.normalize(args[o]);
        if (mask == null) {
            tell(context, actor, "Invalid G-Line mask.");
            return false;
        }
        long duration = glineDuration(context, actor, args[o + 1]);
        if (duration <= 0) {
            return false;
        }
        long now = Instant.now().getEpochSecond();
        String reason = joinFrom(args, o + 2);
        return submit(context, actor, "GLINE'd mask '" + mask + "' for " + RequestService.duration(duration)
                + " with reason '" + reason + "'",
                List.of(new GlineStore.Gline(mask, creator(actor), reason, now + duration, now, true)),
                flags) > 0;
    }

    private boolean block(ServiceContext context, P10User actor, String[] args) {
        GlineFlags flags = glineFlags(context, actor, args, true);
        if (flags == null) {
            return false;
        }
        int o = flags.offset();
        if (args.length < 3 + o) {
            return usage(context, actor, commands.get("block"));
        }
        long duration = glineDuration(context, actor, args[o + 1]);
        if (duration <= 0) {
            return false;
        }
        P10User target = context.networkState().userByNick(args[o]).orElse(null);
        if (target == null) {
            tell(context, actor, "Sorry, couldn't find that user.");
            return false;
        }
        if (!target.numeric().equals(actor.numeric())
                && (isService(context, target) || target.modes().contains('o'))) {
            tell(context, actor, "Target user '" + target.nick()
                    + "' is an oper or a service. Not setting G-Lines.");
            return false;
        }
        long now = Instant.now().getEpochSecond();
        String reason = joinFrom(args, o + 2);
        return submit(context, actor, "BLOCK'ed user '" + target.nick() + "!" + target.ident() + "@"
                + target.host() + "' for " + RequestService.duration(duration) + " with reason '" + reason + "'",
                List.of(new GlineStore.Gline(target.ident() + "@" + target.host(), creator(actor), reason,
                        now + duration, now, true)), flags) > 0;
    }

    private boolean smartGline(ServiceContext context, P10User actor, String[] args) {
        GlineFlags flags = glineFlags(context, actor, args, false);
        if (flags == null) {
            return false;
        }
        int o = flags.offset();
        if (args.length < 3 + o) {
            return usage(context, actor, commands.get("smartgline"));
        }
        String mask = args[o];
        if (mask.startsWith("#") || mask.startsWith("&") || mask.startsWith("$")) {
            tell(context, actor, "Please use \"gline\" for badchan or realname glines.");
            return false;
        }
        if (mask.contains("!")) {
            tell(context, actor, "Use \"gline\" to place nick glines.");
            return false;
        }
        int at = mask.indexOf('@');
        if (at < 0) {
            tell(context, actor, "Mask must contain a username (e.g. user@ip).");
            return false;
        }
        String user = mask.substring(0, at);
        if (user.isEmpty() || user.contains("*") || user.contains("?")) {
            tell(context, actor, "Usernames may not contain wildcards.");
            return false;
        }
        if (GlineStore.parseCidr(mask.substring(at + 1)) == null || GlineStore.normalize(mask) == null) {
            tell(context, actor, "Invalid CIDR mask.");
            return false;
        }
        long duration = glineDuration(context, actor, args[o + 1]);
        if (duration <= 0) {
            return false;
        }
        long now = Instant.now().getEpochSecond();
        String reason = joinFrom(args, o + 2);
        return submit(context, actor, "SMARTGLINE'd mask '" + mask + "' for "
                + RequestService.duration(duration) + " with reason '" + reason + "'",
                List.of(new GlineStore.Gline(mask, creator(actor), reason, now + duration, now, true)),
                flags) > 0;
    }

    private boolean ungline(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        GlineStore.Gline gline = glines.find(args[0]);
        if (gline == null) {
            tell(context, actor, "No such G-Line.");
            return false;
        }
        if (!gline.active()) {
            tell(context, actor, "G-Line was already deactivated.");
            return false;
        }
        GlineStore.Gline off = new GlineStore.Gline(gline.mask(), gline.creator(), gline.reason(),
                gline.expire(), Instant.now().getEpochSecond(), false);
        glines.put(off);
        propagate(context, off, "-");
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " UNGLINE'd mask '" + gline.mask() + "'");
        tell(context, actor, "G-Line deactivated.");
        return true;
    }

    private boolean destroyGline(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 1) {
            return false;
        }
        GlineStore.Gline gline = glines.find(args[0]);
        if (gline == null) {
            tell(context, actor, "No such G-Line.");
            return false;
        }
        glines.remove(gline.mask());
        propagate(context, gline, "%-");
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " DESTROYGLINE'd mask '"
                + gline.mask() + "'");
        tell(context, actor, "G-Line destroyed.");
        return true;
    }

    private boolean clearChannel(ServiceContext context, P10User actor, String[] args) {
        GlineFlags flags = glineFlags(context, actor, args, false);
        if (flags == null) {
            return false;
        }
        int o = flags.offset();
        if (args.length < 2 + o) {
            return usage(context, actor, commands.get("clearchan"));
        }
        P10Channel channel = context.networkState().channel(args[o]).orElse(null);
        if (channel == null) {
            tell(context, actor, "Couldn't find that channel.");
            return false;
        }
        String how = args[o + 1].toLowerCase(Locale.ROOT);
        boolean glineMode = how.equals("gline") || how.equals("glineall");
        if (!glineMode && !how.equals("kick") && !how.equals("kill")) {
            return usage(context, actor, commands.get("clearchan"));
        }
        long duration = 0;
        String reason = "Clearing channel.";
        int reasonAt = glineMode ? o + 3 : o + 2;
        if (glineMode) {
            if (args.length < 3 + o) {
                return usage(context, actor, commands.get("clearchan"));
            }
            duration = glineDuration(context, actor, args[o + 2]);
            if (duration <= 0) {
                return false;
            }
        }
        if (args.length > reasonAt) {
            reason = joinFrom(args, reasonAt);
        }
        List<P10User> victims = new ArrayList<>();
        for (String numeric : channel.memberNumerics()) {
            P10User member = context.networkState().userByNumeric(numeric).orElse(null);
            if (member != null && !isService(context, member) && !member.modes().contains('o')) {
                victims.add(member);
            }
        }
        if (glineMode) {
            long now = Instant.now().getEpochSecond();
            java.util.Map<String, GlineStore.Gline> batch = new LinkedHashMap<>();
            for (P10User victim : victims) {
                if (how.equals("gline") && !victim.accountName().isBlank()) {
                    continue;
                }
                String mask = victim.ident() + "@" + victim.host();
                batch.put(GlineStore.key(mask),
                        new GlineStore.Gline(mask, creator(actor), reason, now + duration, now, true));
            }
            if (batch.isEmpty()) {
                tell(context, actor, "Nobody to G-Line.");
                return false;
            }
            return submit(context, actor, "CLEARCHAN'd channel '" + channel.name() + "' with mode '" + how
                    + "', duration " + RequestService.duration(duration) + " and reason '" + reason + "'",
                    new ArrayList<>(batch.values()), flags) > 0;
        }
        for (P10User victim : victims) {
            if (flags.simulate()) {
                tell(context, actor, "user: " + victim.nick() + "!" + victim.ident() + "@" + victim.host()
                        + " r(" + victim.realName() + ")");
            } else if (how.equals("kick")) {
                context.kickUser(channel.name(), victim.numeric(), reason);
            } else {
                context.killUser(victim.numeric(), reason);
            }
        }
        if (flags.simulate()) {
            tell(context, actor, "Simulation complete. Not clearing channel.");
            return false;
        }
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " CLEARCHAN'd channel '"
                + channel.name() + "' with mode '" + how + "' and reason '" + reason + "'");
        tell(context, actor, "Done.");
        return true;
    }

    private boolean glineStats(ServiceContext context, P10User actor) {
        long now = Instant.now().getEpochSecond();
        glines.removeOlder(now, false);
        int total = 0;
        int host = 0;
        int ip = 0;
        int channel = 0;
        int realName = 0;
        int active = 0;
        for (GlineStore.Gline gline : glines.all()) {
            total++;
            if (gline.activeAt(now)) {
                active++;
            }
            if (gline.isIpMask()) {
                ip++;
            } else if (gline.badChannel()) {
                channel++;
            } else if (gline.realName()) {
                realName++;
            } else {
                host++;
            }
        }
        tell(context, actor, "Total G-Lines set: " + total);
        tell(context, actor, "Hostmask G-Lines:  " + host);
        tell(context, actor, "IPMask G-Lines:    " + ip);
        tell(context, actor, "Channel G-Lines:   " + channel);
        tell(context, actor, "Realname G-Lines:  " + realName);
        tell(context, actor, "Active G-Lines:    " + active);
        tell(context, actor, "Inactive G-Lines:  " + (total - active));
        return true;
    }

    private boolean glist(ServiceContext context, P10User actor, String[] args) {
        String flags = "";
        int o = 0;
        if (args.length > 0 && args[0].startsWith("-")) {
            flags = args[0].substring(1);
            o = 1;
        }
        if (args.length < 1 + o) {
            return usage(context, actor, commands.get("glist"));
        }
        for (char flag : flags.toCharArray()) {
            if ("cfxRori".indexOf(flag) < 0) {
                tell(context, actor, "Invalid flag specified: " + flag);
                return false;
            }
        }
        String mask = args[o];
        boolean count = flags.indexOf('c') >= 0;
        boolean find = flags.indexOf('f') >= 0;
        boolean exact = flags.indexOf('x') >= 0;
        boolean realName = flags.indexOf('R') >= 0;
        boolean owner = flags.indexOf('o') >= 0;
        boolean reason = flags.indexOf('r') >= 0;
        boolean inactive = flags.indexOf('i') >= 0;
        Pattern pattern = GlineStore.glob(mask);
        String findUser = "";
        String findHost = "";
        if (find) {
            int at = mask.indexOf('@');
            if (at < 0) {
                tell(context, actor, "-f needs a user@host mask.");
                return false;
            }
            findUser = mask.substring(0, at);
            findHost = mask.substring(at + 1);
        }
        long now = Instant.now().getEpochSecond();
        List<GlineStore.Gline> found = new ArrayList<>();
        for (GlineStore.Gline gline : glines.all()) {
            if (!inactive && !gline.activeAt(now)) {
                continue;
            }
            boolean match;
            if (owner) {
                match = pattern.matcher(gline.creator()).matches();
            } else if (reason) {
                match = pattern.matcher(gline.reason()).matches();
            } else if (realName) {
                match = gline.realName() && pattern.matcher(gline.mask().substring(2)).matches();
            } else if (find) {
                int at = gline.mask().indexOf('@');
                match = at > 0 && !gline.badChannel() && !gline.realName()
                        && GlineStore.glob(gline.userPart()).matcher(findUser).matches()
                        && (gline.isIpMask() ? GlineStore.parseCidr(findHost) != null
                                && cidrCovers(gline.mask().substring(at + 1), findHost)
                                : GlineStore.glob(gline.mask().substring(at + 1)).matcher(findHost).matches());
            } else if (exact) {
                match = gline.mask().equalsIgnoreCase(mask);
            } else {
                match = pattern.matcher(gline.mask()).matches();
            }
            if (match) {
                found.add(gline);
            }
        }
        if (!count) {
            glineTable(context, actor, found.stream().limit(MAX_SEARCH_RESULTS).toList());
        }
        tell(context, actor, "--- Found " + found.size() + " G-Lines.");
        return true;
    }

    private static boolean cidrCovers(String cidrMask, String address) {
        GlineStore.Cidr range = GlineStore.parseCidr(cidrMask);
        GlineStore.Cidr single = GlineStore.parseCidr(address);
        return range != null && single != null && single.bits() >= range.bits()
                && (range.bits() == 0 || (single.address() >>> (32 - range.bits())) == (range.address() >>> (32 - range.bits())));
    }

    private boolean glineLog(ServiceContext context, P10User actor, String[] args) {
        int id = 0;
        if (args.length > 0) {
            try {
                id = Integer.parseInt(args[0]);
            } catch (NumberFormatException ex) {
                id = 0;
            }
            if (id <= 0) {
                tell(context, actor, "Invalid log ID.");
                return false;
            }
        }
        tell(context, actor, String.format("%-17s %-10s %-10s %-10s %-10s %s", "Time", "ID", "G-Lines",
                "User hits", "Chan hits", "Comment"));
        for (GlineStore.Transaction transaction : glines.log()) {
            if (id == 0 || transaction.id() == id) {
                tell(context, actor, String.format("%-17s %-10d %-10d %-10d %-10d %s",
                        formatTime(transaction.time()), transaction.id(), transaction.glines().size(),
                        transaction.userHits(), transaction.channelHits(), transaction.comment()));
            }
            if (id != 0 && transaction.id() == id) {
                glineTable(context, actor, transaction.glines());
                tell(context, actor, "Done.");
                return true;
            }
        }
        if (id != 0) {
            tell(context, actor, "Log entry for ID " + id + " not found.");
        } else {
            tell(context, actor, "Done.");
        }
        return true;
    }

    private boolean glineUndo(ServiceContext context, P10User actor, String[] args) {
        int id;
        try {
            id = args.length < 1 ? 0 : Integer.parseInt(args[0]);
        } catch (NumberFormatException ex) {
            id = 0;
        }
        GlineStore.Transaction transaction = id <= 0 ? null : glines.transaction(id);
        if (transaction == null) {
            tell(context, actor, "Invalid log ID.");
            return false;
        }
        long now = Instant.now().getEpochSecond();
        for (int i = 0; i < transaction.glines().size(); i++) {
            GlineStore.Gline added = transaction.glines().get(i);
            GlineStore.Gline previous = transaction.before().get(i);
            GlineStore.Gline restored;
            if (previous == null) {
                restored = new GlineStore.Gline(added.mask(), added.creator(), added.reason(), added.expire(),
                        now, false);
            } else {
                restored = new GlineStore.Gline(previous.mask(), previous.creator(), previous.reason(),
                        previous.expire(), now, previous.active());
            }
            glines.put(restored);
            propagate(context, restored);
        }
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " GLINEUNDO'd transaction " + id);
        tell(context, actor, "Done.");
        return true;
    }

    private boolean syncGlines(ServiceContext context, P10User actor) {
        long now = Instant.now().getEpochSecond();
        int count = 0;
        for (GlineStore.Gline gline : glines.all()) {
            if (gline.expire() > now) {
                propagate(context, gline);
                count++;
            }
        }
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " SYNCGLINE'd " + count + " G-Lines.");
        tell(context, actor, "Done.");
        return true;
    }

    private boolean cleanupGlines(ServiceContext context, P10User actor) {
        int count = glines.removeOlder(Instant.now().getEpochSecond(), true);
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " CLEANUPGLINES'd " + count + " G-Lines.");
        tell(context, actor, "Done.");
        return true;
    }

    private boolean loadGlines(ServiceContext context, P10User actor) {
        glines.reload();
        tell(context, actor, "Loaded " + glines.all().size() + " G-Lines.");
        return true;
    }

    private boolean saveGlines(ServiceContext context, P10User actor) {
        glines.saveAll();
        tell(context, actor, "Saved " + glines.all().size() + " G-Lines.");
        return true;
    }

    /** Returns the IPv4 trust hosts of a group formatted for a G-Line mask, or null after telling the actor. */
    private List<String> trustGroupAddresses(ServiceContext context, P10User actor, String selector,
            String user) {
        TrustStore store = new TrustStore(database);
        TrustStore.Group group = store.group(selector).orElse(null);
        if (group == null) {
            tell(context, actor, "Invalid trust group specified.");
            return null;
        }
        if ((group.flags() & TrustStore.RELIABLE_USERNAME) == 0) {
            tell(context, actor, "Sorry, that trust group does not have the \"reliable username\" flag.");
            return null;
        }
        List<String> masks = new ArrayList<>();
        for (TrustStore.Host trustHost : store.hosts()) {
            if (trustHost.groupId() != group.id()) {
                continue;
            }
            TrustCidr cidr = trustHost.cidr();
            if (cidr.network().length != 4) {
                continue;
            }
            masks.add("*!" + user + "@" + (cidr.prefixLength() == 32 ? cidr.address() : cidr.display()));
        }
        if (masks.isEmpty()) {
            tell(context, actor, "That trust group has no IPv4 hosts.");
            return null;
        }
        return masks;
    }

    private boolean trustGline(ServiceContext context, P10User actor, String[] args) {
        GlineFlags flags = glineFlags(context, actor, args, false);
        if (flags == null) {
            return false;
        }
        int o = flags.offset();
        if (args.length < 4 + o) {
            return usage(context, actor, commands.get("trustgline"));
        }
        long duration = glineDuration(context, actor, args[o + 2]);
        if (duration <= 0) {
            return false;
        }
        List<String> masks = trustGroupAddresses(context, actor, args[o], args[o + 1]);
        if (masks == null) {
            return false;
        }
        long now = Instant.now().getEpochSecond();
        String reason = joinFrom(args, o + 3);
        List<GlineStore.Gline> batch = new ArrayList<>();
        for (String mask : masks) {
            if (GlineStore.normalize(mask) == null) {
                tell(context, actor, "Invalid G-Line mask: " + mask);
                return false;
            }
            batch.add(new GlineStore.Gline(mask, creator(actor), reason, now + duration, now, true));
        }
        return submit(context, actor, "TRUSTGLINE'd user '" + args[o + 1] + "' on trust group '" + args[o]
                + "' for " + RequestService.duration(duration) + " with reason '" + reason + "'",
                batch, flags) > 0;
    }

    private boolean trustUngline(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 2) {
            return false;
        }
        List<String> masks = trustGroupAddresses(context, actor, args[0], args[1]);
        if (masks == null) {
            return false;
        }
        int count = 0;
        for (String mask : masks) {
            GlineStore.Gline gline = glines.find(mask);
            if (gline != null && gline.active()) {
                GlineStore.Gline off = new GlineStore.Gline(gline.mask(), gline.creator(), gline.reason(),
                        gline.expire(), Instant.now().getEpochSecond(), false);
                glines.put(off);
                propagate(context, off, "-");
                count++;
            }
        }
        wall(context, NO_OPER, NL_GLINES, new User(actor).describe() + " TRUSTUNGLINE'd user '" + args[1]
                + "' on trust group '" + args[0] + "' (" + count + " G-Lines deactivated)");
        tell(context, actor, "Done.");
        return true;
    }

    private boolean addJupe(ServiceContext context, P10User actor, String[] args) {
        if (args.length < 3) {
            return false;
        }
        String server = args[0];
        String reason = args[2];
        if (!validJupeServer(server)) {
            tell(context, actor, "Invalid server name.");
            return true;
        }
        if (!validJupeReason(reason)) {
            tell(context, actor, "The reason must be 1-150 UTF-8 bytes without control characters.");
            return true;
        }
        long duration = GlineStore.parseDuration(args[1]);
        if (duration <= 0) {
            tell(context, actor, "Invalid duration specified.");
            return true;
        }
        if (duration > JupeStore.MAX_DURATION_SECONDS) {
            tell(context, actor, "A server jupe can last at most "
                    + RequestService.duration(JupeStore.MAX_DURATION_SECONDS) + ".");
            return true;
        }
        long now = Instant.now().getEpochSecond();
        JupeStore.Jupe jupe = new JupeStore.Jupe(server, reason, now + duration, now, true);
        if (!jupes.add(server, reason, jupe.expiresAt(), now, true, now)) {
            tell(context, actor, "There is already a jupe for that server.");
            return true;
        }
        propagateJupe(context, jupe, duration);
        wall(context, NO_OPER, NL_MISC, new User(actor).describe() + " added a server jupe for "
                + server + " expiring in " + RequestService.duration(duration) + ": " + reason);
        tell(context, actor, "Done.");
        return true;
    }

    private boolean setJupeActive(ServiceContext context, P10User actor, String[] args, boolean active) {
        if (args.length < 1) {
            return false;
        }
        String server = args[0];
        if (!validJupeServer(server)) {
            tell(context, actor, "Invalid server name.");
            return true;
        }
        long now = Instant.now().getEpochSecond();
        JupeStore.Jupe current = jupes.find(server, now).orElse(null);
        if (current == null) {
            tell(context, actor, "There is no such jupe.");
            return true;
        }
        if (current.active() == active) {
            tell(context, actor, "This jupe is already " + (active ? "activated." : "deactivated."));
            return true;
        }
        long modifiedAt = Math.max(now, current.lastModified() + 1);
        JupeStore.Jupe updated = jupes.setActive(server, active, modifiedAt, now).orElse(null);
        if (updated == null) {
            tell(context, actor, "The jupe changed before it could be updated.");
            return true;
        }
        propagateJupe(context, updated, updated.expiresAt() - now);
        wall(context, NO_OPER, NL_MISC, new User(actor).describe() + " "
                + (active ? "activated" : "deactivated") + " the server jupe for " + server);
        tell(context, actor, "Done.");
        return true;
    }

    private boolean jupeList(ServiceContext context, P10User actor) {
        List<JupeStore.Jupe> entries = jupes.list(Instant.now().getEpochSecond());
        tell(context, actor, "Server Reason Expires Status");
        for (JupeStore.Jupe jupe : entries) {
            tell(context, actor, jupe.server() + " " + jupe.reason() + " "
                    + RequestService.duration(jupe.expiresAt() - Instant.now().getEpochSecond()) + " "
                    + (jupe.active() ? "activated" : "deactivated"));
        }
        tell(context, actor, "--- End of JUPE list. " + entries.size() + " entries.");
        return true;
    }

    private static void propagateJupe(ServiceContext context, JupeStore.Jupe jupe, long duration) {
        String line = "%s JU * %c%s %d %d :%s".formatted(
                context.serverNumeric(), jupe.active() ? '+' : '-', jupe.server(), duration,
                jupe.lastModified(), jupe.reason());
        if (line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 510) {
            throw new IllegalArgumentException("JUPE data exceeds the P10 line length limit");
        }
        context.sendRaw(line);
    }

    private static boolean validJupeServer(String server) {
        return server != null && server.matches("(?i)[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?");
    }

    private static boolean validJupeReason(String reason) {
        return reason != null && !reason.isBlank()
                && reason.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 150
                && reason.chars().noneMatch(Character::isISOControl);
    }

    private boolean hello(ServiceContext context, P10User actor, String[] args) {
        String account;
        if (args.length == 0) {
            account = actor.accountName();
        } else if (args[0].startsWith("#")) {
            account = usersOfAccount(context, args[0].substring(1)).stream().findFirst()
                    .map(P10User::accountName).orElse("");
            if (account.isBlank()) {
                tell(context, actor, "Cannot find anyone with that account on the network.");
                return false;
            }
        } else {
            P10User target = context.networkState().userByNick(args[0]).orElse(null);
            if (target == null) {
                tell(context, actor, "Supplied nickname is not on the network.");
                return false;
            }
            account = target.accountName();
        }
        if (account.isBlank()) {
            tell(context, actor, "Supplied user is not authed with the network.");
            return false;
        }
        if (users.containsKey(key(account))) {
            tell(context, actor, "Account already registered.");
            return false;
        }
        OperUser created = users.isEmpty() ? new OperUser(account, FIRST_USER_FLAGS, NL_ALL | NL_DEFAULT)
                : new OperUser(account, 0, NL_DEFAULT);
        save(created);
        for (P10User nick : usersOfAccount(context, account)) {
            tell(context, nick, "An account has been created for you (account " + account + ").");
            if (created.flags() != 0) {
                tell(context, nick, "User flags: " + printFlags(created.flags(), USER_FLAG_CHARS, USER_FLAG_BITS));
            }
            tell(context, nick, "Notice flags: " + printFlags(created.noticeLevel(), NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
        }
        wall(context, NO_OPERED, NL_MANAGEMENT, new User(actor).describe() + " just HELLO'ed: " + account);
        return true;
    }

    private boolean userFlags(ServiceContext context, P10User actor, String[] args) {
        OperUser self = users.get(key(actor.accountName()));
        String targetName = null;
        String flags = null;
        if (args.length == 1) {
            if (args[0].startsWith("+") || args[0].startsWith("-")) {
                flags = args[0];
            } else {
                targetName = args[0];
            }
        } else if (args.length == 2) {
            targetName = args[0];
            flags = args[1];
        }
        OperUser target = self;
        if (targetName != null) {
            target = resolve(context, actor, targetName);
            if (target == null) {
                return false;
            }
        }
        if (flags != null) {
            int permitted = permittedModifications(self, target);
            FlagChange change = applyFlags(target.flags(), flags, USER_FLAG_CHARS, USER_FLAG_BITS);
            if (change.unknown()) {
                tell(context, actor, "Unknown flag(s) supplied.");
                return false;
            }
            if (change.result() == target.flags()) {
                tell(context, actor, "No changes made to existing flags.");
            } else if (((change.result() ^ target.flags()) & ~permitted) != 0) {
                tell(context, actor, "Flag alterations denied.");
                wall(context, NO_OPER, NL_MANAGEMENT, actor.nick() + "/" + self.account() + " ("
                        + printFlags(self.flags(), USER_FLAG_CHARS, USER_FLAG_BITS)
                        + ") attempted to use USERFLAGS on " + target.account() + " ("
                        + printFlags(target.flags(), USER_FLAG_CHARS, USER_FLAG_BITS) + "): "
                        + flagDiff(target.flags(), change.result(), USER_FLAG_CHARS, USER_FLAG_BITS));
                return false;
            } else {
                OperUser before = target;
                target = new OperUser(target.account(), change.result(),
                        updatedNoticeLevel(before.flags(), change.result(), before.noticeLevel()));
                save(target);
                tell(context, actor, "Flag alterations complete.");
                wall(context, NO_OPER, NL_MANAGEMENT, actor.nick() + "/" + self.account() + " ("
                        + printFlags(self.flags(), USER_FLAG_CHARS, USER_FLAG_BITS)
                        + ") successfully used USERFLAGS on " + target.account() + " ("
                        + printFlags(before.flags(), USER_FLAG_CHARS, USER_FLAG_BITS) + "): "
                        + flagDiff(before.flags(), target.flags(), USER_FLAG_CHARS, USER_FLAG_BITS));
                for (P10User nick : usersOfAccount(context, target.account())) {
                    if (!nick.numeric().equals(actor.numeric())) {
                        tell(context, nick, "!!! " + actor.nick() + "/" + self.account() + " just used USERFLAGS on you: "
                                + flagDiff(before.flags(), target.flags(), USER_FLAG_CHARS, USER_FLAG_BITS));
                        tell(context, nick, "Your user flags are now: "
                                + printFlags(target.flags(), USER_FLAG_CHARS, USER_FLAG_BITS));
                        tell(context, nick, "Your notice flags are now: "
                                + printFlags(target.noticeLevel(), NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
                    }
                }
            }
        }
        String who = target == self ? "Your" : "For " + target.account();
        tell(context, actor, who + " user flags are: " + printFlags(target.flags(), USER_FLAG_CHARS, USER_FLAG_BITS));
        tell(context, actor, who + " notice flags are: "
                + printFlags(target.noticeLevel(), NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
        return true;
    }

    private boolean noticeFlags(ServiceContext context, P10User actor, String[] args) {
        OperUser self = users.get(key(actor.accountName()));
        if (args.length == 1 && (args[0].startsWith("+") || args[0].startsWith("-"))) {
            int permitted = permittedNoticeFlags(self.flags());
            FlagChange change = applyFlags(self.noticeLevel(), args[0], NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS);
            if (change.unknown()) {
                tell(context, actor, "Unknown flag(s) supplied.");
                return false;
            }
            if (change.result() == self.noticeLevel()) {
                tell(context, actor, "No changes made to existing flags.");
            } else if (((change.result() ^ self.noticeLevel()) & ~permitted) != 0) {
                tell(context, actor, "Flag alterations denied.");
                wall(context, NO_OPER, NL_MANAGEMENT, actor.nick() + "/" + self.account()
                        + " attempted to NOTICEFLAGS: " + flagDiff(self.noticeLevel(), change.result(),
                                NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
                return false;
            } else {
                OperUser before = self;
                self = new OperUser(self.account(), self.flags(), change.result());
                save(self);
                tell(context, actor, "Flag alterations complete.");
                wall(context, NO_OPER, NL_MANAGEMENT, actor.nick() + "/" + self.account()
                        + " successfully used NOTICEFLAGS: " + flagDiff(before.noticeLevel(),
                                self.noticeLevel(), NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
            }
        } else if (args.length == 1) {
            OperUser target = resolve(context, actor, args[0]);
            if (target == null) {
                return false;
            }
            if (!target.account().equalsIgnoreCase(self.account())) {
                tell(context, actor, "Notice flags for " + target.account() + " are: "
                        + printFlags(target.noticeLevel(), NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
                return true;
            }
        }
        tell(context, actor, "Your notice flags are: "
                + printFlags(self.noticeLevel(), NOTICE_FLAG_CHARS, NOTICE_FLAG_BITS));
        return true;
    }

    private boolean delUser(ServiceContext context, P10User actor, String[] args) {
        if (args.length != 1) {
            return false;
        }
        OperUser self = users.get(key(actor.accountName()));
        OperUser target = resolve(context, actor, args[0]);
        if (target == null) {
            return false;
        }
        boolean isSelf = target.account().equalsIgnoreCase(self.account());
        String ourFlags = printFlags(self.flags(), USER_FLAG_CHARS, USER_FLAG_BITS);
        String targetFlags = printFlags(target.flags(), USER_FLAG_CHARS, USER_FLAG_BITS);
        if (!isSelf && permittedModifications(self, target) == 0) {
            tell(context, actor, "Deletion denied.");
            wall(context, NO_OPER, NL_MANAGEMENT, actor.nick() + "/" + self.account() + " (" + ourFlags
                    + ") attempted to DELUSER " + target.account() + " (" + targetFlags + ")");
            return false;
        }
        for (P10User nick : usersOfAccount(context, target.account())) {
            if (!nick.numeric().equals(actor.numeric())) {
                tell(context, nick, "!!! " + actor.nick() + "/" + self.account() + " (" + ourFlags
                        + ") just DELUSERed you.");
            }
        }
        remove(target.account());
        wall(context, NO_OPER, NL_MANAGEMENT, actor.nick() + "/" + self.account() + " (" + ourFlags
                + ") successfully used DELUSER on " + target.account() + " (" + targetFlags + ")");
        tell(context, actor, isSelf ? "You have been deleted." : "User " + target.account() + " deleted.");
        return true;
    }

    // ------------------------------------------------------------------ policy

    private OperUser operUser(P10User user) {
        return user.accountName().isBlank() ? null : users.get(key(user.accountName()));
    }

    private boolean permitted(int level, P10User user) {
        if (level == NO_ANYONE) {
            return true;
        }
        if ((level & OPERED) != 0 && !user.modes().contains('o')) {
            return false;
        }
        if ((level & AUTHED) != 0) {
            if (user.accountName().isBlank()) {
                return false;
            }
            if ((level & ACCOUNT) == ACCOUNT) {
                OperUser au = operUser(user);
                if (au == null) {
                    return false;
                }
                if ((level & DEVELOPER) != 0 && (au.flags() & DEVELOPER) == 0) {
                    return false;
                } else if ((level & OPER) != 0 && (au.flags() & (OPER | DEVELOPER)) == 0) {
                    return false;
                } else if ((level & STAFF) != 0 && (au.flags() & (DEVELOPER | OPER | STAFF)) == 0) {
                    return false;
                }
                if ((level & SEC) != 0 && (au.flags() & (DEVELOPER | SEC)) == 0) {
                    return false;
                }
                if ((level & TRUST) != 0 && (au.flags() & (DEVELOPER | TRUST)) == 0) {
                    return false;
                }
                return (level & RELAY) == 0 || (au.flags() & (DEVELOPER | RELAY)) != 0;
            }
        }
        return true;
    }

    private static int permittedNoticeFlags(int userFlags) {
        int result = NL_NOTICES;
        if ((userFlags & DEVELOPER) != 0) {
            result |= NL_ALL_COMMANDS;
        }
        if ((userFlags & (OPER | DEVELOPER)) != 0) {
            result |= NL_OPER_FLAGS;
        }
        if ((userFlags & (SEC | DEVELOPER)) != 0) {
            result |= NL_CLONING;
        }
        if ((userFlags & (TRUST | DEVELOPER)) != 0) {
            result |= NL_TRUSTS | NL_CLONING | NL_CLEANUP;
        }
        return result;
    }

    private static int updatedNoticeLevel(int oldFlags, int newFlags, int noticeLevel) {
        int result = noticeLevel & permittedNoticeFlags(newFlags);
        if ((oldFlags & OPER) == 0 && (newFlags & (OPER | DEVELOPER)) != 0) {
            result |= NL_OPER_FLAGS;
        }
        if ((oldFlags & SEC) == 0 && (newFlags & (SEC | DEVELOPER)) != 0) {
            result |= NL_CLONING;
        }
        if ((oldFlags & TRUST) == 0 && (newFlags & (TRUST | DEVELOPER)) != 0) {
            result |= NL_TRUSTS | NL_CLONING | NL_CLEANUP;
        }
        if ((oldFlags & DEVELOPER) == 0 && (newFlags & DEVELOPER) != 0) {
            result |= NL_ALL_COMMANDS;
        }
        return result;
    }

    /** User flags the acting user may change on the target; 0 means no modification at all. */
    private static int permittedModifications(OperUser actor, OperUser target) {
        int permitted = 0;
        boolean self = actor.account().equalsIgnoreCase(target.account());
        if ((actor.flags() & (OPER | DEVELOPER)) != 0) {
            permitted |= STAFF;
            if (self) {
                permitted |= OPER;
            }
        }
        if (self) {
            if ((actor.flags() & (SEC | DEVELOPER)) != 0) {
                permitted |= SEC;
            }
            if ((actor.flags() & (TRUST | DEVELOPER)) != 0) {
                permitted |= TRUST;
            }
        }
        if ((actor.flags() & DEVELOPER) != 0) {
            permitted |= ALL_USER_FLAGS;
        }
        if (!self && (target.flags() & (OPER | DEVELOPER)) != 0 && (actor.flags() & DEVELOPER) == 0) {
            return 0;
        }
        return permitted;
    }

    // ------------------------------------------------------------------ output

    /** Sends a line to one user; notice unless the user turned notices off. */
    private void tell(ServiceContext context, P10User user, String text) {
        OperUser au = operUser(user);
        boolean notice = au == null || (au.noticeLevel() & NL_NOTICES) != 0;
        for (String line : text.split("\n")) {
            if (notice) {
                context.sendRaw(context.serviceNumeric() + " O " + user.numeric() + " :" + line);
            } else {
                context.reply(user.numeric(), line);
            }
        }
    }

    /** Notifies every permitted, logged-in operator that subscribed to the notice level. */
    private void wall(ServiceContext context, int level, int noticeLevel, String text) {
        for (P10User candidate : context.networkState().users()) {
            OperUser au = operUser(candidate);
            if (au != null && (au.noticeLevel() & noticeLevel) != 0 && permitted(level, candidate)) {
                tell(context, candidate, text);
            }
        }
    }

    // ----------------------------------------------------------------- helpers

    private OperUser resolve(ServiceContext context, P10User actor, String name) {
        if (name.startsWith("#")) {
            OperUser found = users.get(key(name.substring(1)));
            if (found == null) {
                tell(context, actor, "Account not found.");
            }
            return found;
        }
        P10User nick = context.networkState().userByNick(name).orElse(null);
        if (nick == null) {
            tell(context, actor, "Nickname not on the network.");
            return null;
        }
        if (nick.accountName().isBlank()) {
            tell(context, actor, "User is not authed with the network.");
            return null;
        }
        OperUser found = users.get(key(nick.accountName()));
        if (found == null) {
            tell(context, actor, "User does not have an account.");
        }
        return found;
    }

    private static List<P10User> usersOfAccount(ServiceContext context, String account) {
        return context.networkState().users().stream()
                .filter(candidate -> candidate.accountName().equalsIgnoreCase(account)).toList();
    }

    private static boolean isService(ServiceContext context, P10User target) {
        return target.numeric().equals(context.serviceNumeric())
                || target.serverNumeric().equals(context.serverNumeric()) || target.modes().contains('k');
    }

    private static String[] split(String text, int maxParams) {
        if (maxParams <= 0 || text.isBlank()) {
            return new String[0];
        }
        List<String> parts = new ArrayList<>();
        String rest = text.trim();
        while (!rest.isEmpty() && parts.size() < maxParams - 1) {
            String[] pair = rest.split("\\s+", 2);
            parts.add(pair[0]);
            rest = pair.length > 1 ? pair[1] : "";
        }
        if (!rest.isEmpty()) {
            parts.add(rest);
        }
        return parts.toArray(String[]::new);
    }

    private static FlagChange applyFlags(int current, String spec, String chars, int[] bits) {
        boolean adding = true;
        int result = current;
        for (char flag : spec.toCharArray()) {
            if (flag == '+') {
                adding = true;
            } else if (flag == '-') {
                adding = false;
            } else {
                int index = chars.indexOf(flag);
                if (index < 0) {
                    return new FlagChange(true, current);
                }
                result = adding ? result | bits[index] : result & ~bits[index];
            }
        }
        return new FlagChange(false, result);
    }

    private static String printFlags(int flags, String chars, int[] bits) {
        StringBuilder out = new StringBuilder("+");
        for (int i = 0; i < bits.length; i++) {
            if ((flags & bits[i]) != 0) {
                out.append(chars.charAt(i));
            }
        }
        return out.toString();
    }

    private static String flagDiff(int before, int after, String chars, int[] bits) {
        StringBuilder added = new StringBuilder();
        StringBuilder removed = new StringBuilder();
        for (int i = 0; i < bits.length; i++) {
            boolean was = (before & bits[i]) != 0;
            boolean is = (after & bits[i]) != 0;
            if (is && !was) {
                added.append(chars.charAt(i));
            } else if (was && !is) {
                removed.append(chars.charAt(i));
            }
        }
        return (added.isEmpty() ? "" : "+" + added) + (removed.isEmpty() ? "" : "-" + removed);
    }

    private static String prefix(Set<Character> modes) {
        String result = "";
        if (modes.contains('y')) {
            result += "!";
        }
        if (modes.contains('q')) {
            result += "~";
        }
        if (modes.contains('a')) {
            result += "&";
        }
        if (modes.contains('o')) {
            result += "@";
        }
        if (modes.contains('h')) {
            result += "%";
        }
        if (modes.contains('v')) {
            result += "+";
        }
        return result;
    }

    private static String modeString(Set<Character> modes) {
        return modes.stream().sorted().map(String::valueOf).reduce("", String::concat);
    }

    private static String formatTime(long seconds) {
        return seconds <= 0 ? "never" : TIME_FORMAT.format(Instant.ofEpochSecond(seconds));
    }

    private static Pattern glob(String mask) {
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

    private static String key(String account) {
        return account.toLowerCase(Locale.ROOT);
    }

    // ----------------------------------------------------------------- storage

    private void save(OperUser operUser) {
        users.put(key(operUser.account()), operUser);
        try (Connection connection = database.open();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_operserv_users WHERE account_key = ?");
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO jserv_operserv_users (account_key, account, flags, noticelevel) "
                             + "VALUES (?, ?, ?, ?)")) {
            delete.setString(1, key(operUser.account()));
            delete.executeUpdate();
            insert.setString(1, key(operUser.account()));
            insert.setString(2, operUser.account());
            insert.setLong(3, operUser.flags());
            insert.setLong(4, operUser.noticeLevel());
            insert.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save OperServ user", ex);
        }
    }

    private void remove(String account) {
        users.remove(key(account));
        try (Connection connection = database.open();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_operserv_users WHERE account_key = ?")) {
            delete.setString(1, key(account));
            delete.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to remove OperServ user", ex);
        }
    }
}
