package net.midiandmore.jserv;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

final class ChanServService implements P10Service {
    // Ranks used for comparisons; the store keeps the legacy values (see storedLevel/rank).
    private static final int ACCESS_VOICE = 1;
    private static final int ACCESS_HALFOP = 2;
    private static final int ACCESS_OP = 3;
    private static final int ACCESS_MASTER = 4;
    private static final int ACCESS_FOUNDER = 5;
    private static final int ACCESS_OWNER = 6;
    private static final int MAX_AUTH_ATTEMPTS = 5;
    private static final int MAX_ACCESS_LIST = 12;
    private static final String PASSWORD_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    private static final String CHANNEL_MODE_ORDER = "ntspilkmcCrDuNMTRKjH";
    private static final String STANDARD_CHANNEL_MODES = "tnNCR";
    private static final long FLAG_AUTOOP = 1L;
    private static final long FLAG_BANNED = 1L << 1;
    private static final long FLAG_DENY = 1L << 2;
    private static final long FLAG_AUTOVOICE = 1L << 3;
    private static final long FLAG_QUIET = 1L << 4;
    private static final long FLAG_NOINFO = 1L << 5;
    private static final long FLAG_TOPIC = 1L << 6;
    private static final long FLAG_HIDEWELCOME = 1L << 7;
    private static final long FLAG_PROTECT = 1L << 8;
    private static final long FLAG_INFO = 1L << 9;
    private static final long FLAG_KNOWN = 1L << 10;
    private static final long FLAG_AUTOINVITE = 1L << 11;
    private static final long FLAG_VOICE = ChanServStore.CHANLEV_FLAG_VOICE;
    private static final long FLAG_HALFOP = ChanServStore.CHANLEV_FLAG_HALFOP;
    private static final long FLAG_OP = ChanServStore.CHANLEV_FLAG_OP;
    private static final long FLAG_MASTER = ChanServStore.CHANLEV_FLAG_MASTER;
    private static final long FLAG_OWNER = ChanServStore.CHANLEV_FLAG_OWNER;
    private static final long FLAG_AUTOHALFOP = 1L << 17;
    private static final long FLAG_AUTOADMIN = 1L << 18;
    private static final long FLAG_AUTOOWNER = 1L << 19;
    private static final long CHAN_FLAG_AUTOOP = 1L << 0;
    private static final long CHAN_FLAG_BITCH = 1L << 1;
    private static final long CHAN_FLAG_AUTOLIMIT = 1L << 2;
    private static final long CHAN_FLAG_ENFORCE = 1L << 3;
    private static final long CHAN_FLAG_FORCETOPIC = 1L << 4;
    private static final long CHAN_FLAG_AUTOVOICE = 1L << 5;
    private static final long CHAN_FLAG_INFO = 1L << 6;
    private static final long CHAN_FLAG_KNOWNONLY = 1L << 8;
    private static final long CHAN_FLAG_PROTECT = 1L << 9;
    private static final long CHAN_FLAG_NOINFO = 1L << 10;
    private static final long CHAN_FLAG_TOPICSAVE = 1L << 11;
    private static final long CHAN_FLAG_VOICEALL = 1L << 12;
    private static final long CHAN_FLAG_ACHIEVEMENTS = 1L << 15;
    private static final long CHAN_FLAG_WELCOME = ChanServStore.CHAN_FLAG_WELCOME;
    private static final long CHAN_FLAG_SUSPENDED = ChanServStore.CHAN_FLAG_SUSPENDED;
    private static final long CHAN_FLAG_ALL = (1L << 16) - 1;
    private static final long CHAN_FLAG_USERCONTROL = CHAN_FLAG_AUTOOP | CHAN_FLAG_BITCH | CHAN_FLAG_AUTOLIMIT
            | CHAN_FLAG_ENFORCE | CHAN_FLAG_FORCETOPIC | CHAN_FLAG_AUTOVOICE | CHAN_FLAG_PROTECT
            | CHAN_FLAG_TOPICSAVE | CHAN_FLAG_VOICEALL | CHAN_FLAG_WELCOME | CHAN_FLAG_KNOWNONLY
            | CHAN_FLAG_ACHIEVEMENTS;
    private static final long USER_FLAG_NOTICE = 1L << 2;
    private static final long USER_FLAG_STAFF = ChanServStore.USER_FLAG_STAFF;
    private static final long USER_FLAG_OPER = ChanServStore.USER_FLAG_OPER;
    private static final long USER_FLAG_DEV = ChanServStore.USER_FLAG_DEV;
    private static final long USER_FLAG_PROTECT = 1L << 7;
    private static final long USER_FLAG_HELPER = ChanServStore.USER_FLAG_HELPER;
    private static final long USER_FLAG_ADMIN = ChanServStore.USER_FLAG_ADMIN;
    private static final long USER_FLAG_INFO = 1L << 10;
    private static final long USER_FLAG_ACHIEVEMENTS = 1L << 13;
    private static final long USER_FLAG_TRUST = 1L << 15;
    private static final long USER_FLAG_INACTIVE = 1L << 0;
    private static final long USER_FLAG_GLINE = 1L << 1;
    private static final long USER_FLAG_SUSPENDED = 1L << 4;
    private static final long USER_FLAG_DELAYED_GLINE = 1L << 11;
    private static final long USER_FLAG_NO_AUTH_LIMIT = 1L << 12;
    private static final long USER_FLAG_CLEANUP_EXEMPT = 1L << 14;
    private static final long USER_FLAG_OPER_PRIVILEGES = USER_FLAG_OPER | USER_FLAG_ADMIN | USER_FLAG_DEV;
    private static final long USER_FLAG_STAFF_PRIVILEGES = USER_FLAG_STAFF | USER_FLAG_HELPER | USER_FLAG_OPER
            | USER_FLAG_ADMIN | USER_FLAG_DEV;
    private static final long USER_FLAG_SELF_REMOVABLE = USER_FLAG_OPER | USER_FLAG_DEV | USER_FLAG_PROTECT
            | USER_FLAG_HELPER | USER_FLAG_ADMIN | USER_FLAG_STAFF;
    private static final long USER_FLAG_ALL = USER_FLAG_INACTIVE | USER_FLAG_GLINE | USER_FLAG_NOTICE
            | USER_FLAG_STAFF | USER_FLAG_SUSPENDED | USER_FLAG_OPER | USER_FLAG_DEV | USER_FLAG_PROTECT
            | USER_FLAG_HELPER | USER_FLAG_ADMIN | USER_FLAG_INFO | USER_FLAG_DELAYED_GLINE
            | USER_FLAG_NO_AUTH_LIMIT | USER_FLAG_ACHIEVEMENTS | USER_FLAG_CLEANUP_EXEMPT | USER_FLAG_TRUST;
    private static final String USER_FLAG_ORDER = "acdDgGhiLnopqITz";
    private static final Map<Character, Long> USER_FLAGS = Map.ofEntries(
            Map.entry('I', USER_FLAG_INACTIVE),
            Map.entry('g', USER_FLAG_GLINE),
            Map.entry('n', USER_FLAG_NOTICE),
            Map.entry('q', USER_FLAG_STAFF),
            Map.entry('z', USER_FLAG_SUSPENDED),
            Map.entry('o', USER_FLAG_OPER),
            Map.entry('d', USER_FLAG_DEV),
            Map.entry('p', USER_FLAG_PROTECT),
            Map.entry('h', USER_FLAG_HELPER),
            Map.entry('a', USER_FLAG_ADMIN),
            Map.entry('i', USER_FLAG_INFO),
            Map.entry('G', USER_FLAG_DELAYED_GLINE),
            Map.entry('L', USER_FLAG_NO_AUTH_LIMIT),
            Map.entry('c', USER_FLAG_ACHIEVEMENTS),
            Map.entry('D', USER_FLAG_CLEANUP_EXEMPT),
            Map.entry('T', USER_FLAG_TRUST));
    private static final long ROLE_FLAGS = FLAG_VOICE | FLAG_HALFOP | FLAG_OP | FLAG_MASTER | FLAG_OWNER;
    private static final long PUNISH_FLAGS = FLAG_BANNED | FLAG_DENY | FLAG_QUIET;
    private static final long PERSONAL_FLAGS = FLAG_HIDEWELCOME | FLAG_AUTOINVITE;
    private static final String CHANLEV_FLAG_ORDER = "abcdefghijkmnopqstvw";
    private static final String CHAN_FLAG_ORDER = "abcefghijkpstvwz";
    private static final Map<Character, Long> CHAN_FLAGS = Map.ofEntries(
            Map.entry('a', CHAN_FLAG_AUTOOP),
            Map.entry('b', CHAN_FLAG_BITCH),
            Map.entry('c', CHAN_FLAG_AUTOLIMIT),
            Map.entry('e', CHAN_FLAG_ENFORCE),
            Map.entry('f', CHAN_FLAG_FORCETOPIC),
            Map.entry('g', CHAN_FLAG_AUTOVOICE),
            Map.entry('h', CHAN_FLAG_ACHIEVEMENTS),
            Map.entry('i', CHAN_FLAG_INFO),
            Map.entry('j', ChanServStore.CHAN_FLAG_JOINED),
            Map.entry('k', CHAN_FLAG_KNOWNONLY),
            Map.entry('p', CHAN_FLAG_PROTECT),
            Map.entry('s', CHAN_FLAG_NOINFO),
            Map.entry('t', CHAN_FLAG_TOPICSAVE),
            Map.entry('v', CHAN_FLAG_VOICEALL),
            Map.entry('w', ChanServStore.CHAN_FLAG_WELCOME),
            Map.entry('z', 1L << 14));
    private static final Map<Character, Long> CHANLEV_FLAGS = Map.ofEntries(
            Map.entry('a', FLAG_AUTOOP),
            Map.entry('b', FLAG_BANNED),
            Map.entry('c', FLAG_AUTOHALFOP),
            Map.entry('d', FLAG_DENY),
            Map.entry('e', FLAG_AUTOADMIN),
            Map.entry('f', FLAG_AUTOOWNER),
            Map.entry('g', FLAG_AUTOVOICE),
            Map.entry('h', FLAG_HALFOP),
            Map.entry('i', FLAG_INFO),
            Map.entry('j', FLAG_AUTOINVITE),
            Map.entry('k', FLAG_KNOWN),
            Map.entry('m', FLAG_MASTER),
            Map.entry('n', FLAG_OWNER),
            Map.entry('o', FLAG_OP),
            Map.entry('p', FLAG_PROTECT),
            Map.entry('q', FLAG_QUIET),
            Map.entry('s', FLAG_NOINFO),
            Map.entry('t', FLAG_TOPIC),
            Map.entry('v', FLAG_VOICE),
            Map.entry('w', FLAG_HIDEWELCOME));
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("HELLO", "HELLO <email> <email> <password>",
                    "Create an account with your chosen password; registration details are queued for email delivery."),
            new ServiceCommandHelp.Command("REQUESTPASSWORD", "REQUESTPASSWORD <account> <email>",
                    "Email a confirmation code if you forgot your password."),
            new ServiceCommandHelp.Command("CONFIRMPASSWORD", "CONFIRMPASSWORD <account> <code>",
                    "Confirm the emailed code; a temporary password is then emailed. Log in manually with AUTH."),
            new ServiceCommandHelp.Command("AUTH", "AUTH <account> <password>", "Authenticate to your account."),
            new ServiceCommandHelp.Command("LOGIN", "LOGIN <account> <password>", "Alias for AUTH."),
            new ServiceCommandHelp.Command("IDENTIFY", "IDENTIFY <account> <password>", "Alias for AUTH."),
            new ServiceCommandHelp.Command("USERFLAGS", "USERFLAGS [<account|nick>] [<+flags|-flags>]",
                    "View or change account flags. Elevated and security flags are restricted by privilege."),
            new ServiceCommandHelp.Command("WHOAMI", "WHOAMI", "Show your account and linked online nicks."),
            new ServiceCommandHelp.Command("WHOIS", "WHOIS <nick|#account>",
                    "Show a registered account and its linked online nicks."),
            new ServiceCommandHelp.Command("NEWPASS", "NEWPASS <new-password>", "Change your authenticated account password."),
            new ServiceCommandHelp.Command("REGISTER", "REGISTER <#channel>", "Register a channel you are currently op in."),
            new ServiceCommandHelp.Command("INFO", "INFO <#channel>", "Show channel registration and access information."),
            new ServiceCommandHelp.Command("ACCESS", "ACCESS <#channel> [<account> <level>]",
                    "List or change channel access; only higher-ranked users can change another user's access."),
            new ServiceCommandHelp.Command("CHANLEV", "CHANLEV <#channel> [<account> [<+flags|-flags>]]",
                    "View flags or add/remove them with +letters/-letters. Flags: +a autoop, +b banned, "
                            + "+c autohalfop, +d deny-op, +e autoadmin, +f autoowner, +g autovoice, "
                            + "+h halfop, +i info, +j autoinvite, +k known, "
                            + "+m master, +n owner (use GIVEOWNER), +o op, +p protect, +q quiet, "
                            + "+s noinfo, +t topic, +v voice, +w hide-welcome. Owners manage masters; "
                            + "masters manage lower access. Users can change their own non-punishment "
                            + "and personal flags."),
            new ServiceCommandHelp.Command("CHANFLAGS", "CHANFLAGS <#channel> [<+flags|-flags>]",
                    "View or change channel flags. Viewing requires op access; changing requires master access. "
                            + "Use SUSPENDCHAN or UNSUSPENDCHAN to change +z suspension state."),
            new ServiceCommandHelp.Command("AUTOLIMIT", "AUTOLIMIT <#channel> [<threshold>]",
                    "View or change the number of free channel slots maintained by +c AUTOLIMIT."),
            new ServiceCommandHelp.Command("ADDCHAN", "ADDCHAN <#channel> [<founder> [<+flags>]]",
                    "Register a channel for a ChanServ operator."),
            new ServiceCommandHelp.Command("DELCHAN", "DELCHAN <#channel> <reason>",
                    "Remove a registered channel (ChanServ operators only)."),
            new ServiceCommandHelp.Command("RENCHAN", "RENCHAN <#old> <#new>",
                    "Move a registration and its settings to another channel name."),
            new ServiceCommandHelp.Command("SUSPENDCHAN", "SUSPENDCHAN <#channel> <reason>",
                    "Suspend ChanServ service in a channel."),
            new ServiceCommandHelp.Command("UNSUSPENDCHAN", "UNSUSPENDCHAN <#channel> <reason>",
                    "Resume ChanServ service in a suspended channel."),
            new ServiceCommandHelp.Command("SUSPENDCHANLIST", "SUSPENDCHANLIST <pattern>",
                    "List suspended channels matching a wildcard pattern."),
            new ServiceCommandHelp.Command("GIVEOWNER", "GIVEOWNER <#channel> <account> [<confirmation-code>]",
                    "Promote an existing channel master to owner through a two-step confirmation."),
            new ServiceCommandHelp.Command("REQUESTOWNER", "REQUESTOWNER <#channel>",
                    "Request owner access when no owner is listed and you hold the highest remaining access."),
            new ServiceCommandHelp.Command("INVITE", "INVITE [<#channel>]",
                    "Invite yourself to registered channels where you have voice or known access."),
            new ServiceCommandHelp.Command("ADDUSER", "ADDUSER <#channel> <account> <level>",
                    "Grant an account access to a registered channel."),
            new ServiceCommandHelp.Command("REMOVEUSER", "REMOVEUSER <#channel> <account>",
                    "Remove an account from a registered channel's access list."),
            new ServiceCommandHelp.Command("CHANMODE", "CHANMODE <#channel> [<modes> [<arguments>...]]",
                    "View or configure enforced and denied channel modes; changes require master access."),
            new ServiceCommandHelp.Command("OP", "OP <#channel> <nick>", "Give channel operator status."),
            new ServiceCommandHelp.Command("DEOP", "DEOP <#channel> <nick>", "Remove channel operator status."),
            new ServiceCommandHelp.Command("VOICE", "VOICE <#channel> <nick>", "Give channel voice status."),
            new ServiceCommandHelp.Command("DEVOICE", "DEVOICE <#channel> <nick>", "Remove channel voice status."),
            new ServiceCommandHelp.Command("OWNER", "OWNER <#channel> <nick>", "Give channel owner status when extended modes are enabled."),
            new ServiceCommandHelp.Command("DEOWNER", "DEOWNER <#channel> <nick>", "Remove channel owner status."),
            new ServiceCommandHelp.Command("ADMIN", "ADMIN <#channel> <nick>", "Give channel admin status when extended modes are enabled."),
            new ServiceCommandHelp.Command("DEADMIN", "DEADMIN <#channel> <nick>", "Remove channel admin status."),
            new ServiceCommandHelp.Command("HALFOP", "HALFOP <#channel> <nick>", "Give channel half-operator status."),
            new ServiceCommandHelp.Command("DEHALFOP", "DEHALFOP <#channel> <nick>", "Remove channel half-operator status."),
            new ServiceCommandHelp.Command("DEOPALL", "DEOPALL <#channel>", "Remove operator status from channel members."),
            new ServiceCommandHelp.Command("DEVOICEALL", "DEVOICEALL <#channel>", "Remove voice status from channel members."),
            new ServiceCommandHelp.Command("BAN", "BAN <#channel> <nick!ident@host> [<reason>]",
                    "Add a persistent channel ban."),
            new ServiceCommandHelp.Command("TEMPBAN", "TEMPBAN <#channel> <mask> <duration> [<reason>]",
                    "Apply a channel ban for a duration such as 30m, 2h, or 3d."),
            new ServiceCommandHelp.Command("PERMBAN", "PERMBAN <#channel> <nick!ident@host> [<reason>]",
                    "Alias for BAN."),
            new ServiceCommandHelp.Command("BANLIST", "BANLIST <#channel>", "List persistent channel bans."),
            new ServiceCommandHelp.Command("BANDEL", "BANDEL <#channel> <mask>", "Remove a persistent channel ban."),
            new ServiceCommandHelp.Command("UNBAN", "UNBAN <#channel> <mask>", "Alias for BANDEL."),
            new ServiceCommandHelp.Command("UNBANME", "UNBANME <#channel>", "Remove bans matching your current host."),
            new ServiceCommandHelp.Command("BANCLEAR", "BANCLEAR <#channel>", "Clear persistent channel bans."),
            new ServiceCommandHelp.Command("USERS", "USERS <#channel>", "List channel members and their status."),
            new ServiceCommandHelp.Command("SETTOPIC", "SETTOPIC <#channel> <topic>", "Set the registered channel topic."),
            new ServiceCommandHelp.Command("CLEARTOPIC", "CLEARTOPIC <#channel>", "Clear the channel topic."),
            new ServiceCommandHelp.Command("WELCOME", "WELCOME <#channel> [<text>]", "View, set, or clear the channel welcome message."),
            new ServiceCommandHelp.Command("COMMENT", "COMMENT <#channel> [<text>]", "View, set, or clear the channel comment."),
            new ServiceCommandHelp.Command("CHANNELCOMMENT", "CHANNELCOMMENT <#channel> [<text>]", "Alias for COMMENT."),
            new ServiceCommandHelp.Command("REJOIN", "REJOIN <#channel>", "Make ChanServ rejoin the channel."),
            new ServiceCommandHelp.Command("DROP", "DROP <#channel>", "Drop a registered channel."));

    private record ParsedModePolicy(String forcedModes, String deniedModes, String key, Integer limit) {
    }

    private record OwnerGrant(String channel, String actorAccount, String targetAccount, String token, long expiresAt) {
    }

    private final ChanServStore store;
    private final Map<String, String> authenticatedUsers = new ConcurrentHashMap<>();
    private final Map<String, Integer> failedAuthentications = new ConcurrentHashMap<>();
    private final Set<String> networkAuthenticatedUsers = ConcurrentHashMap.newKeySet();
    private final Map<String, OwnerGrant> pendingOwnerGrants = new ConcurrentHashMap<>();
    private final Set<String> processingExpiredBans = ConcurrentHashMap.newKeySet();

    private final boolean extendedModes;

    ChanServService(ChanServStore store) {
        this(store, false);
    }

    /** With extendedModes, founder gets +q, master +a and halfop +h instead of plain +o / +v. */
    ChanServService(ChanServStore store, boolean extendedModes) {
        this.store = store;
        this.extendedModes = extendedModes;
    }

    @Override
    public void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            reply(context, sourceNumeric, "Use HELP for ChanServ commands.");
            return;
        }
        String[] parts = trimmed.split("\\s+", 4);
        String command = parts[0].toUpperCase(Locale.ROOT);
        switch (command) {
            case "HELP" -> {
                if (parts.length == 1) {
                    showCommandList(context, sourceNumeric);
                } else if (parts.length == 2) {
                    showCommandHelp(context, sourceNumeric, parts[1]);
                } else {
                    reply(context, sourceNumeric, "Usage: HELP [<command>]");
                }
            }
            case "SHOWCOMMANDS" -> {
                if (parts.length > 1) {
                    reply(context, sourceNumeric, "Usage: SHOWCOMMANDS");
                } else {
                    showCommandList(context, sourceNumeric);
                }
            }
            case "HELLO" -> hello(context, sourceNumeric, sourceNick, parts);
            case "REQUESTPASSWORD" -> requestPassword(context, sourceNumeric, parts);
            case "CONFIRMPASSWORD" -> confirmPassword(context, sourceNumeric, parts);
            case "AUTH", "LOGIN", "IDENTIFY" -> authenticate(context, sourceNumeric, parts);
            case "USERFLAGS" -> userFlags(context, sourceNumeric, parts);
            case "WHOAMI" -> whoAmI(context, sourceNumeric);
            case "WHOIS" -> whoIs(context, sourceNumeric, parts);
            case "NEWPASS" -> changePassword(context, sourceNumeric, parts);
            case "REGISTER" -> registerChannel(context, sourceNumeric, parts);
            case "INFO" -> channelInfo(context, sourceNumeric, parts);
            case "ACCESS" -> access(context, sourceNumeric, parts);
            case "CHANLEV" -> chanlev(context, sourceNumeric, parts);
            case "CHANFLAGS" -> channelFlags(context, sourceNumeric, parts);
            case "AUTOLIMIT" -> autoLimit(context, sourceNumeric, parts);
            case "ADDCHAN" -> addRegisteredChannel(context, sourceNumeric, parts);
            case "DELCHAN" -> deleteRegisteredChannel(context, sourceNumeric, parts);
            case "RENCHAN" -> renameRegisteredChannel(context, sourceNumeric, parts);
            case "SUSPENDCHAN" -> suspendChannel(context, sourceNumeric, parts);
            case "UNSUSPENDCHAN" -> unsuspendChannel(context, sourceNumeric, parts);
            case "SUSPENDCHANLIST" -> listSuspendedChannels(context, sourceNumeric, parts);
            case "GIVEOWNER" -> giveOwner(context, sourceNumeric, parts);
            case "REQUESTOWNER" -> requestOwner(context, sourceNumeric, parts);
            case "INVITE" -> invite(context, sourceNumeric, parts);
            case "ADDUSER" -> addUser(context, sourceNumeric, parts);
            case "REMOVEUSER" -> removeUser(context, sourceNumeric, parts);
            case "CHANMODE" -> channelModes(context, sourceNumeric, parts);
            case "OP", "DEOP", "VOICE", "DEVOICE" -> memberMode(context, sourceNumeric, command, parts);
            case "OWNER", "DEOWNER", "ADMIN", "DEADMIN", "HALFOP", "DEHALFOP" ->
                    extendedMemberMode(context, sourceNumeric, command, parts);
            case "DEOPALL", "DEVOICEALL" -> clearMemberModes(context, sourceNumeric, command, parts);
            case "BAN", "PERMBAN" -> addBan(context, sourceNumeric, parts, false);
            case "TEMPBAN" -> addBan(context, sourceNumeric, parts, true);
            case "BANLIST" -> listBans(context, sourceNumeric, parts);
            case "BANDEL", "UNBAN" -> removeBan(context, sourceNumeric, parts);
            case "UNBANME" -> unbanSelf(context, sourceNumeric, parts);
            case "BANCLEAR" -> clearBans(context, sourceNumeric, parts);
            case "USERS" -> channelUsers(context, sourceNumeric, parts);
            case "SETTOPIC", "CLEARTOPIC" -> setTopic(context, sourceNumeric, command, parts);
            case "WELCOME", "COMMENT", "CHANNELCOMMENT" -> channelText(context, sourceNumeric, command, parts);
            case "REJOIN" -> rejoin(context, sourceNumeric, parts);
            case "DROP" -> dropChannel(context, sourceNumeric, parts);
            default -> reply(context, sourceNumeric, "Unknown ChanServ command. Use HELP.");
        }
    }

    private void showCommandList(ServiceContext context, String numeric) {
        List<ServiceCommandHelp.Command> available = commandHelp(context, numeric);
        reply(context, numeric, "ChanServ commands:");
        List<ServiceCommandHelp.Command> sorted = available.stream()
                .sorted(java.util.Comparator.comparing(
                        ServiceCommandHelp.Command::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        int commandWidth = sorted.stream()
                .map(ServiceCommandHelp.Command::name).mapToInt(String::length).max().orElse(0);
        for (ServiceCommandHelp.Command command : sorted) {
            String name = command.name();
            reply(context, numeric, name + " ".repeat(commandWidth - name.length()) + "  -  "
                    + compactDescription(command.description()));
        }
        reply(context, numeric, "Use HELP <command> for details.");
    }

    private static String compactDescription(String description) {
        String compact = description.replaceAll("\\s+", " ").trim();
        if (compact.length() <= 60) {
            return compact;
        }
        int cut = compact.lastIndexOf(' ', 57);
        return compact.substring(0, cut > 0 ? cut : 57) + "...";
    }

    private void showCommandHelp(ServiceContext context, String numeric, String commandName) {
        ServiceCommandHelp.Command requested = COMMANDS.stream()
                .filter(command -> command.name().equalsIgnoreCase(commandName))
                .findFirst().orElse(null);
        if (requested == null) {
            ServiceCommandHelp.help("ChanServ", COMMANDS, commandName, line -> reply(context, numeric, line));
            return;
        }
        List<ServiceCommandHelp.Command> available = commandHelp(context, numeric);
        if (available.stream().noneMatch(command -> command.name().equalsIgnoreCase(commandName))) {
            reply(context, numeric, requested.name() + " is not currently available to your account.");
            return;
        }
        ServiceCommandHelp.help("ChanServ", available, commandName, line -> reply(context, numeric, line));
    }

    private List<ServiceCommandHelp.Command> commandHelp(ServiceContext context, String numeric) {
        String account = authenticatedUsers.get(numeric);
        List<ChanServStore.ChannelAccessSummary> access = account == null
                ? List.of() : store.channelAccessSummaries(account);
        int maximumChannelAccess = access.stream().mapToInt(summary -> {
            if (summary.founder().equalsIgnoreCase(account)) {
                return ACCESS_FOUNDER;
            }
            int storedRank = rank(summary.accessLevel());
            int flagsRank = channelAccessLevelFromFlags(summary.accessFlags(), summary.founder(), account);
            return Math.max(storedRank, flagsRank);
        }).max().orElse(0);
        boolean founderSomewhere = access.stream()
                .anyMatch(summary -> summary.founder().equalsIgnoreCase(account));
        boolean loggedIn = account != null;
        long allChannelFlags = access.stream()
                .mapToLong(ChanServStore.ChannelAccessSummary::accessFlags)
                .reduce(0L, (left, right) -> left | right);
        return COMMANDS.stream()
                .filter(command -> commandAvailable(
                        context, numeric, account, command.name(), maximumChannelAccess,
                        founderSomewhere, allChannelFlags))
                .filter(command -> !loggedIn || !isAuthenticationCommand(command.name()))
                .map(command -> new ServiceCommandHelp.Command(command.name(), command.usage(),
                        command.description()))
                .toList();
    }

    private boolean commandAvailable(ServiceContext context, String numeric, String account, String command,
            int maximumChannelAccess, boolean founderSomewhere, long allChannelFlags) {
        if (isExtendedModeCommand(command) && !extendedModes) {
            return false;
        }
        boolean loggedIn = account != null;
        long accountFlags = loggedIn ? store.accountFlags(account) : 0;
        boolean operator = (accountFlags & USER_FLAG_OPER_PRIVILEGES) != 0;
        boolean staff = (accountFlags & USER_FLAG_STAFF_PRIVILEGES) != 0;
        switch (command) {
            case "HELP", "SHOWCOMMANDS", "HELLO", "REQUESTPASSWORD", "CONFIRMPASSWORD", "AUTH", "LOGIN", "IDENTIFY" -> {
                return true;
            }
            case "WHOAMI", "WHOIS", "NEWPASS", "USERFLAGS" -> {
                return loggedIn;
            }
            case "ADDCHAN" -> {
                return operator;
            }
            case "SUSPENDCHANLIST" -> {
                return staff;
            }
            case "DELCHAN", "RENCHAN", "SUSPENDCHAN", "UNSUSPENDCHAN" -> {
                return operator;
            }
            default -> { }
        }

        if ("REGISTER".equals(command)) {
            return canRegisterAnyChannel(context, numeric, loggedIn);
        }
        return switch (command) {
            case "INFO" -> true;
            case "CHANLEV" -> loggedIn;
            case "ACCESS", "ADDUSER", "REMOVEUSER", "REQUESTOWNER", "DEOPALL", "DEVOICEALL",
                    "BAN", "PERMBAN", "TEMPBAN", "BANCLEAR", "SETTOPIC", "CLEARTOPIC" ->
                    maximumChannelAccess >= ACCESS_MASTER
                            || (("DEOPALL".equals(command) || "DEVOICEALL".equals(command))
                                    && (allChannelFlags & FLAG_TOPIC) != 0);
            case "CHANFLAGS", "AUTOLIMIT", "CHANMODE", "WELCOME", "COMMENT", "CHANNELCOMMENT",
                    "BANLIST", "UNBANME", "REJOIN", "OP", "DEOP", "HALFOP", "DEHALFOP",
                    "BANDEL", "UNBAN" -> maximumChannelAccess >= ACCESS_OP;
            case "GIVEOWNER", "OWNER", "DEOWNER" ->
                    maximumChannelAccess >= ACCESS_FOUNDER;
            case "INVITE", "VOICE", "DEVOICE" ->
                    maximumChannelAccess >= ACCESS_VOICE || (allChannelFlags & FLAG_KNOWN) != 0;
            case "ADMIN", "DEADMIN" -> maximumChannelAccess >= ACCESS_MASTER;
            case "USERS" -> canUseUsersOnAnyChannel(context, numeric);
            case "DROP" -> founderSomewhere;
            default -> false;
        };
    }

    private static int channelAccessLevelFromFlags(long flags, String founder, String account) {
        if ((flags & FLAG_OWNER) != 0) {
            return founder.equalsIgnoreCase(account) ? ACCESS_FOUNDER : ACCESS_OWNER;
        }
        if ((flags & FLAG_MASTER) != 0) {
            return ACCESS_MASTER;
        }
        if ((flags & FLAG_OP) != 0) {
            return ACCESS_OP;
        }
        if ((flags & FLAG_HALFOP) != 0) {
            return ACCESS_HALFOP;
        }
        return (flags & FLAG_VOICE) != 0 ? ACCESS_VOICE : 0;
    }

    private boolean canRegisterAnyChannel(ServiceContext context, String numeric, boolean loggedIn) {
        if (!loggedIn) {
            return false;
        }
        return context.networkState().channels().stream()
                .filter(channel -> channel.memberNumerics().contains(numeric))
                .filter(channel -> hasOperatorStatus(channel.memberModes().getOrDefault(numeric, Set.of())))
                .anyMatch(channel -> store.channel(channel.name()).isEmpty());
    }

    private static boolean canUseUsersOnAnyChannel(ServiceContext context, String numeric) {
        return context.networkState().channels().stream()
                .anyMatch(channel -> channel.memberNumerics().contains(numeric));
    }

    private static boolean isExtendedModeCommand(String command) {
        return switch (command) {
            case "OWNER", "DEOWNER", "ADMIN", "DEADMIN", "HALFOP", "DEHALFOP" -> true;
            default -> false;
        };
    }

    private static boolean isAuthenticationCommand(String command) {
        return switch (command) {
            case "HELLO", "REQUESTPASSWORD", "CONFIRMPASSWORD", "AUTH", "LOGIN", "IDENTIFY" -> true;
            default -> false;
        };
    }

    @Override
    public void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.UserRemoved removed) {
            authenticatedUsers.remove(removed.user().numeric());
            failedAuthentications.remove(removed.user().numeric());
            networkAuthenticatedUsers.remove(removed.user().numeric());
            pendingOwnerGrants.remove(removed.user().numeric());
            removed.channels().forEach(channel -> updateAutoLimit(context, channel));
        } else if (event instanceof P10Event.UserIntroduced introduced) {
            syncNetworkAuthentication(introduced.user());
            String username = authenticatedUsers.get(introduced.user().numeric());
            if (username != null) {
                inviteAutomatically(context, introduced.user().numeric(), username);
            }
        } else if (event instanceof P10Event.UserJoined joined) {
            syncNetworkAuthentication(joined.user());
            String username = authenticatedUsers.get(joined.user().numeric());
            if (username != null) {
                inviteAutomatically(context, joined.user().numeric(), username);
            }
            if (isChannelSuspended(joined.channel().name())) {
                return;
            }
            applyStoredAccess(context, joined.user(), joined.channel());
            enforceRegisteredBan(context, joined.user(), joined.channel());
            enforceKnownOnly(context, joined.user(), joined.channel());
            applyVoiceAll(context, joined.user(), joined.channel());
            announceWelcome(context, joined.user(), joined.channel());
            if (joined.user().numeric().equals(context.serviceNumeric())) {
                setStandardChannelModes(context, joined.channel());
                P10Channel current = context.networkState().channel(joined.channel().name()).orElse(joined.channel());
                enforceChannelModes(context, current);
                for (String member : joined.channel().memberNumerics()) {
                    context.networkState().userByNumeric(member).ifPresent(user -> {
                        syncNetworkAuthentication(user);
                        applyStoredAccess(context, user, joined.channel());
                        enforceRegisteredBan(context, user, joined.channel());
                        enforceKnownOnly(context, user, joined.channel());
                        applyVoiceAll(context, user, joined.channel());
                    });
                }
            }
            updateAutoLimit(context, joined.channel());
        } else if (event instanceof P10Event.UserParted parted) {
            removeRegisteredOnlyMode(context, parted.user().numeric(), parted.channel());
            updateAutoLimit(context, parted.channel());
        } else if (event instanceof P10Event.UserKicked kicked) {
            removeRegisteredOnlyMode(context, kicked.user().numeric(), kicked.channel());
            updateAutoLimit(context, kicked.channel());
        } else if (event instanceof P10Event.ChannelBurst burst) {
            ChanServStore.RegisteredChannel registration = store.channel(burst.channel().name()).orElse(null);
            if (registration != null && (registration.flags() & CHAN_FLAG_SUSPENDED) != 0) {
                return;
            }
            if (registration != null && (registration.flags() & ChanServStore.CHAN_FLAG_JOINED) != 0) {
                joinAndEnforce(context, burst.channel());
            }
            updateAutoLimit(context, burst.channel(), false, registration);
            for (String numeric : burst.channel().memberNumerics()) {
                context.networkState().userByNumeric(numeric)
                        .ifPresent(user -> {
                            syncNetworkAuthentication(user);
                            if (registration != null) {
                                applyStoredAccess(context, user, burst.channel(), registration);
                                enforceRegisteredBan(context, user, burst.channel(), registration);
                                enforceKnownOnly(context, user, burst.channel(), registration);
                                applyVoiceAll(context, user, burst.channel(), registration);
                            }
                        });
            }
        } else if (event instanceof P10Event.ChannelCreated created) {
            if (!isChannelSuspended(created.channel().name())
                    && store.channel(created.channel().name())
                    .filter(channel -> (channel.flags() & ChanServStore.CHAN_FLAG_JOINED) != 0).isPresent()) {
                context.joinChannel(created.channel().name());
            }
        } else if (event instanceof P10Event.ChannelModesChanged changed) {
            if (isChannelSuspended(changed.channel().name())) {
                return;
            }
            enforceChannelModes(context, changed.channel());
            updateAutoLimit(context, changed.channel());
            for (String member : changed.channel().memberNumerics()) {
                context.networkState().userByNumeric(member).ifPresent(user -> {
                    syncNetworkAuthentication(user);
                    applyStoredAccess(context, user, changed.channel());
                    enforceRegisteredBan(context, user, changed.channel());
                    enforceKnownOnly(context, user, changed.channel());
                });
            }
        } else if (event instanceof P10Event.ChannelTopicChanged changed) {
            enforceChannelTopic(context, changed);
        } else if (event instanceof P10Event.UserAccountChanged changed) {
            syncNetworkAuthentication(changed.current());
            if (authenticatedUsers.containsKey(changed.current().numeric())) {
                inviteAutomatically(context, changed.current().numeric(),
                        authenticatedUsers.get(changed.current().numeric()));
                for (P10Channel channel : context.networkState().channels()) {
                    if (channel.memberNumerics().contains(changed.current().numeric())
                            && !isChannelSuspended(channel.name())) {
                        applyStoredAccess(context, changed.current(), channel);
                    }
                }
            }
        }
    }

    @Override
    public List<String> burstChannels() {
        return store.registeredChannels().stream()
                .filter(channel -> (channel.flags() & ChanServStore.CHAN_FLAG_JOINED) != 0
                        && (channel.flags() & CHAN_FLAG_SUSPENDED) == 0)
                .map(ChanServStore.RegisteredChannel::name)
                .toList();
    }

    @Override
    public char burstChannelMode() {
        return 'o';
    }

    @Override
    public String savedChannelTopic(String channel) {
        if (store.channel(channel).isEmpty()) {
            return "";
        }
        return store.channelSetting(channel, "topic").orElse("");
    }

    @Override
    public void onTimer(ServiceContext context) {
        expireChannelBans(context);
    }

    private void syncNetworkAuthentication(P10User user) {
        if (user.accountName().isBlank()) {
            if (networkAuthenticatedUsers.remove(user.numeric())) {
                authenticatedUsers.remove(user.numeric());
            }
            return;
        }
        String registeredAccount = store.accountName(user.accountName()).orElse(null);
        if (registeredAccount == null) {
            if (networkAuthenticatedUsers.remove(user.numeric())) {
                authenticatedUsers.remove(user.numeric());
            }
            return;
        }
        authenticatedUsers.put(user.numeric(), registeredAccount);
        networkAuthenticatedUsers.add(user.numeric());
        failedAuthentications.remove(user.numeric());
    }

    private void hello(ServiceContext context, String numeric, String nick, String[] parts) {
        if (parts.length < 4) {
            reply(context, numeric, "Usage: HELLO <email> <email> <password>");
            return;
        }
        if (authenticatedUsers.containsKey(numeric)) {
            reply(context, numeric, "You are already logged in.");
            return;
        }
        if (!validAccount(nick)) {
            reply(context, numeric, "Your current nick cannot be used as an account name.");
            return;
        }
        if (!parts[1].equals(parts[2])) {
            reply(context, numeric, "The email addresses do not match.");
            return;
        }
        if (!validEmail(parts[1])) {
            reply(context, numeric, "Please provide a valid email address.");
            return;
        }

        if (store.mailQuotaExceeded(parts[1], Instant.now().getEpochSecond())) {
            reply(context, numeric, "Too many emails were sent to that address recently; try again later.");
            return;
        }
        String password = parts[3];
        if (!validPassword(password)) {
            reply(context, numeric, "Password must be 8-128 characters and contain a letter and a number.");
            return;
        }
        boolean created = store.createAccount(nick, parts[1], password, Instant.now().getEpochSecond());
        if (!created) {
            reply(context, numeric, "An account with that name already exists.");
            return;
        }
        reply(context, numeric, "Account " + clean(nick)
                + " created. Open the activation link from the email before logging in.");
    }

    private void requestPassword(ServiceContext context, String numeric, String[] parts) {
        if (parts.length != 3) {
            reply(context, numeric, "Usage: REQUESTPASSWORD <account> <email>");
            return;
        }
        if (authenticatedUsers.containsKey(numeric)) {
            reply(context, numeric, "You are already logged in; use NEWPASS to change your password.");
            return;
        }
        if (failedAuthentications.getOrDefault(numeric, 0) >= MAX_AUTH_ATTEMPTS) {
            reply(context, numeric, "Too many attempts; reconnect before trying again.");
            return;
        }
        // Identical reply for unknown accounts and wrong emails so accounts cannot be enumerated.
        if (!store.requestPasswordReset(parts[1], parts[2], Instant.now().getEpochSecond(), 3600)) {
            failedAuthentications.merge(numeric, 1, Integer::sum);
        }
        reply(context, numeric, "If the account and email match, a confirmation code was queued for email "
                + "delivery. Send CONFIRMPASSWORD <account> <code> within one hour.");
    }

    private void confirmPassword(ServiceContext context, String numeric, String[] parts) {
        if (parts.length != 3) {
            reply(context, numeric, "Usage: CONFIRMPASSWORD <account> <code>");
            return;
        }
        if (authenticatedUsers.containsKey(numeric)) {
            reply(context, numeric, "You are already logged in; use NEWPASS to change your password.");
            return;
        }
        if (failedAuthentications.getOrDefault(numeric, 0) >= MAX_AUTH_ATTEMPTS) {
            reply(context, numeric, "Too many attempts; reconnect before trying again.");
            return;
        }
        if (!store.confirmPasswordReset(parts[1], parts[2], randomPassword(), Instant.now().getEpochSecond())) {
            failedAuthentications.merge(numeric, 1, Integer::sum);
            reply(context, numeric, "The code is invalid or expired.");
            return;
        }
        reply(context, numeric, "A temporary password was queued for email delivery. Log in manually with AUTH "
                + "and change it with NEWPASS.");
    }

    private void authenticate(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3) {
            reply(context, numeric, "Usage: AUTH <username> <password>");
            return;
        }
        if (failedAuthentications.getOrDefault(numeric, 0) >= MAX_AUTH_ATTEMPTS) {
            reply(context, numeric, "Too many authentication attempts; reconnect before trying again.");
            return;
        }
        if (!store.authenticate(parts[1], parts[2])) {
            failedAuthentications.merge(numeric, 1, Integer::sum);
            reply(context, numeric, "Authentication failed.");
            return;
        }
        pendingOwnerGrants.remove(numeric);
        authenticatedUsers.put(numeric, parts[1]);
        networkAuthenticatedUsers.remove(numeric);
        failedAuthentications.remove(numeric);
        context.setUserAccount(numeric, store.accountName(parts[1]).orElse(parts[1]),
                Instant.now().getEpochSecond(), store.accountId(parts[1]));
        reply(context, numeric, "You are now logged in as " + clean(parts[1]) + ".");
        for (P10Channel channel : context.networkState().channels()) {
            if (channel.memberNumerics().contains(numeric)) {
                context.networkState().userByNumeric(numeric)
                        .ifPresent(user -> applyStoredAccess(context, user, channel));
            }
        }
        inviteAutomatically(context, numeric, parts[1]);
    }

    private void userFlags(ServiceContext context, String numeric, String[] parts) {
        String account = authenticatedUsers.get(numeric);
        if (account == null) {
            reply(context, numeric, "You must log in before changing user flags.");
            return;
        }
        String target = account;
        String changes = null;
        if (parts.length == 2) {
            if (parts[1].startsWith("+") || parts[1].startsWith("-")) {
                changes = parts[1];
            } else {
                target = findUserFlagTarget(context, parts[1]);
            }
        } else if (parts.length == 3) {
            target = findUserFlagTarget(context, parts[1]);
            changes = parts[2];
        } else if (parts.length > 3) {
            reply(context, numeric, "Usage: USERFLAGS [<account|nick>] [<+flags|-flags>]");
            return;
        }
        if (target == null) {
            reply(context, numeric, "No registered account was found for that user.");
            return;
        }
        boolean self = target.equalsIgnoreCase(account);
        long actorFlags = store.accountFlags(account);
        if (!self && (actorFlags & USER_FLAG_OPER_PRIVILEGES) == 0) {
            reply(context, numeric, "You are not authorized to view or change another account's user flags.");
            return;
        }
        long oldFlags = store.accountFlags(target);
        if (changes != null) {
            long changedFlags = parseUserFlagChanges(changes);
            if (changedFlags < 0) {
                reply(context, numeric, "Usage: USERFLAGS [<account|nick>] [<+flags|-flags>]");
                return;
            }
            long allowedFlags = changeableUserFlags(actorFlags);
            if (!canChangeUserFlags(changes, oldFlags, allowedFlags, self)) {
                reply(context, numeric, "You are not authorized to change one or more requested user flags.");
                return;
            }
            long flags = applyUserFlagChanges(oldFlags, changes);
            if ((flags & USER_FLAG_STAFF_PRIVILEGES) == 0) {
                flags &= ~USER_FLAG_PROTECT;
            }
            if (flags != oldFlags && !store.updateAccountFlags(target, flags)) {
                reply(context, numeric, "The user flags could not be updated.");
                return;
            }
            if (flags != oldFlags) {
                reply(context, numeric, self ? "Your user flags have been updated."
                        : "User flags for " + clean(target) + " have been updated.");
            }
            oldFlags = flags;
        }
        String label = self ? "Your user flags are " : "User flags for " + clean(target) + " are ";
        reply(context, numeric, label + formatUserFlags(oldFlags) + " (" + describeUserFlags(oldFlags) + ").");
    }

    private String findUserFlagTarget(ServiceContext context, String target) {
        P10User onlineUser = context.networkState().userByNick(target).orElse(null);
        if (onlineUser != null) {
            String authenticatedAccount = authenticatedUsers.get(onlineUser.numeric());
            if (authenticatedAccount != null) {
                return store.accountName(authenticatedAccount).orElse(authenticatedAccount);
            }
        }
        String username = target.startsWith("#") ? target.substring(1) : target;
        return store.accountName(username).orElse(null);
    }

    private static long changeableUserFlags(long actorFlags) {
        long changeable = USER_FLAG_NOTICE | USER_FLAG_ACHIEVEMENTS;
        if ((actorFlags & USER_FLAG_DEV) != 0) {
            return USER_FLAG_ALL;
        }
        if ((actorFlags & USER_FLAG_ADMIN) != 0) {
            return changeable | USER_FLAG_PROTECT | USER_FLAG_TRUST | USER_FLAG_OPER | USER_FLAG_HELPER
                    | USER_FLAG_CLEANUP_EXEMPT | USER_FLAG_STAFF;
        }
        if ((actorFlags & USER_FLAG_OPER) != 0) {
            return changeable | USER_FLAG_PROTECT | USER_FLAG_TRUST;
        }
        if ((actorFlags & USER_FLAG_STAFF_PRIVILEGES) != 0) {
            return changeable | USER_FLAG_PROTECT;
        }
        return changeable;
    }

    private static boolean canChangeUserFlags(String changes, long oldFlags, long allowedFlags, boolean self) {
        boolean adding = true;
        for (char character : changes.toCharArray()) {
            if (character == '+') {
                adding = true;
            } else if (character == '-') {
                adding = false;
            } else {
                long bit = USER_FLAGS.get(character);
                if ((bit & allowedFlags) == 0
                        && (adding || !self || (bit & USER_FLAG_SELF_REMOVABLE) == 0 || (oldFlags & bit) == 0)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void whoAmI(ServiceContext context, String numeric) {
        String account = authenticatedUsers.get(numeric);
        if (account == null) {
            reply(context, numeric, "You are not logged in.");
            return;
        }
        showAccount(context, numeric, account, true);
    }

    private void whoIs(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2) {
            reply(context, numeric, "Usage: WHOIS <nick|#account>");
            return;
        }
        if (!authenticatedUsers.containsKey(numeric)) {
            reply(context, numeric, "You must log in before using WHOIS.");
            return;
        }
        String account;
        if (parts[1].startsWith("#")) {
            account = store.accountName(parts[1].substring(1)).orElse(null);
        } else {
            P10User target = context.networkState().userByNick(parts[1]).orElse(null);
            account = target == null ? null : authenticatedUsers.get(target.numeric());
        }
        if (account == null) {
            reply(context, numeric, "No registered account was found for " + clean(parts[1]) + ".");
            return;
        }
        showAccount(context, numeric, account, account.equalsIgnoreCase(authenticatedUsers.get(numeric)));
    }

    private void showAccount(ServiceContext context, String numeric, String account, boolean self) {
        List<String> linkedNicks = context.networkState().users().stream()
                .filter(user -> account.equalsIgnoreCase(authenticatedUsers.get(user.numeric())))
                .map(P10User::nick)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
        reply(context, numeric, "Account: " + clean(account));
        reply(context, numeric, "Linked online nicks: "
                + (linkedNicks.isEmpty() ? "(none)" : String.join(", ", linkedNicks)));
        store.accountCreatedAt(account).ifPresent(createdAt -> reply(context, numeric, "Registered: "
                + Instant.ofEpochSecond(createdAt)));
        if (self) {
            reply(context, numeric, "Current nick: "
                    + context.networkState().userByNumeric(numeric).map(P10User::nick).map(ChanServService::clean)
                            .orElse("(offline)"));
            reply(context, numeric, "User flags: " + formatUserFlags(store.accountFlags(account)));
        }
    }

    private static long parseUserFlagChanges(String input) {
        if (input.isEmpty()) {
            return -1;
        }
        boolean hasSign = false;
        boolean expectingFlag = true;
        long changedFlags = 0;
        for (char character : input.toCharArray()) {
            if (character == '+' || character == '-') {
                if (hasSign && expectingFlag) {
                    return -1;
                }
                hasSign = true;
                expectingFlag = true;
                continue;
            }
            if (!hasSign || !USER_FLAGS.containsKey(character)) {
                return -1;
            }
            changedFlags |= USER_FLAGS.get(character);
            expectingFlag = false;
        }
        return hasSign && !expectingFlag ? changedFlags : -1;
    }

    private static long applyUserFlagChanges(long flags, String changes) {
        boolean adding = true;
        for (char character : changes.toCharArray()) {
            if (character == '+') {
                adding = true;
            } else if (character == '-') {
                adding = false;
            } else {
                long bit = USER_FLAGS.get(character);
                flags = adding ? flags | bit : flags & ~bit;
            }
        }
        return flags;
    }

    private static String formatUserFlags(long flags) {
        StringBuilder result = new StringBuilder("+");
        for (char character : USER_FLAG_ORDER.toCharArray()) {
            if ((flags & USER_FLAGS.get(character)) != 0) {
                result.append(character);
            }
        }
        return result.length() == 1 ? "(none)" : result.toString();
    }

    private static String describeUserFlags(long flags) {
        List<String> descriptions = new ArrayList<>();
        for (char character : USER_FLAG_ORDER.toCharArray()) {
            if ((flags & USER_FLAGS.get(character)) != 0) {
                descriptions.add(switch (character) {
                    case 'I' -> "+I INACTIVE";
                    case 'g' -> "+g GLINE";
                    case 'n' -> "+n NOTICE";
                    case 'q' -> "+q STAFF";
                    case 'z' -> "+z SUSPENDED";
                    case 'o' -> "+o OPER";
                    case 'd' -> "+d DEVELOPER";
                    case 'p' -> "+p PROTECT";
                    case 'h' -> "+h HELPER";
                    case 'a' -> "+a ADMIN";
                    case 'i' -> "+i INFO";
                    case 'G' -> "+G DELAYED-GLINE";
                    case 'L' -> "+L NO-AUTH-LIMIT";
                    case 'c' -> "+c ACHIEVEMENTS";
                    case 'D' -> "+D CLEANUP-EXEMPT";
                    case 'T' -> "+T TRUST";
                    default -> throw new IllegalStateException("Unknown user flag: " + character);
                });
            }
        }
        return descriptions.isEmpty() ? "no flags" : String.join(", ", descriptions);
    }

    private void changePassword(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 4) {
            reply(context, numeric, "Usage: NEWPASS <oldpassword> <newpassword> <newpassword>");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null) {
            reply(context, numeric, "You must log in before changing your password.");
            return;
        }
        if (!store.authenticate(username, parts[1])) {
            reply(context, numeric, "Authentication failed.");
            return;
        }
        if (!parts[2].equals(parts[3])) {
            reply(context, numeric, "The new passwords do not match.");
            return;
        }
        if (!validPassword(parts[2])) {
            reply(context, numeric, "Password must be 8-128 characters and contain a letter and a number.");
            return;
        }
        if (!store.updatePassword(username, parts[2], Instant.now().getEpochSecond())) {
            reply(context, numeric, "The password could not be changed.");
            return;
        }
        reply(context, numeric, "Your password has been changed.");
    }

    private void registerChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: REGISTER <#channel>");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null) {
            reply(context, numeric, "You must log in before registering a channel.");
            return;
        }
        P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
        if (channel == null || !channel.memberNumerics().contains(numeric)
                || !hasOperatorStatus(channel.memberModes().getOrDefault(numeric, Set.of()))) {
            reply(context, numeric, "You must be an operator on the channel to register it.");
            return;
        }
        if (!store.registerChannel(channel.name(), username, Instant.now().getEpochSecond())) {
            reply(context, numeric, "That channel is already registered.");
            return;
        }
        context.networkState().channel(channel.name())
                .ifPresentOrElse(current -> joinAndEnforce(context, current),
                        () -> context.joinChannel(channel.name()));
        reply(context, numeric, channel.name() + " is now registered to " + clean(username) + ".");
    }

    private void channelInfo(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: INFO <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if ((channel.flags() & CHAN_FLAG_NOINFO) != 0
                && (username == null || accessLevel(channel, username) < ACCESS_OP)) {
            reply(context, numeric, "Channel information for " + channel.name() + " is restricted.");
            return;
        }
        reply(context, numeric, channel.name() + " is registered to " + clean(channel.founder()) + ".");
        reply(context, numeric, "Registration timestamp: " + channel.registeredAt() + ".");
    }

    private void channelFlags(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1]) || parts.length > 3) {
            reply(context, numeric, "Usage: CHANFLAGS <#channel> [<+flags|-flags>]");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        int level = username == null ? 0 : accessLevel(registration, username);
        if (level < ACCESS_OP) {
            reply(context, numeric, "You need op access to view channel flags.");
            return;
        }
        long flags = registration.flags();
        if (parts.length == 3) {
            if (level < ACCESS_MASTER) {
                reply(context, numeric, "You need master access to change channel flags.");
                return;
            }
            long changedFlags = parseFlagChanges(parts[2], CHAN_FLAGS);
            if (changedFlags < 0) {
                reply(context, numeric, "Usage: CHANFLAGS <#channel> [<+flags|-flags>]");
                return;
            }
            if ((changedFlags & CHAN_FLAG_SUSPENDED) != 0) {
                reply(context, numeric, "Use SUSPENDCHAN or UNSUSPENDCHAN to change suspension state.");
                return;
            }
            long actorFlags = store.accountFlags(username);
            long changeableFlags = (actorFlags & USER_FLAG_DEV) != 0 ? CHAN_FLAG_ALL : CHAN_FLAG_USERCONTROL;
            if (!onlyChangesAllowed(parts[2], changeableFlags)) {
                reply(context, numeric, "You are not authorized to change one or more requested channel flags.");
                return;
            }
            long updatedFlags = applyFlagChanges(flags, parts[2], CHAN_FLAGS);
            if ((updatedFlags & CHAN_FLAG_AUTOLIMIT) != 0
                    && (flags & CHAN_FLAG_AUTOLIMIT) == 0
                    && store.channelModePolicy(registration.name())
                            .filter(policy -> policy.forcedModes().contains("l")
                                    || policy.deniedModes().contains("l"))
                            .isPresent()) {
                reply(context, numeric, "Remove the channel's fixed +l/-l CHANMODE policy before enabling AUTOLIMIT.");
                return;
            }
            if (updatedFlags != flags && !store.updateChannelFlags(registration.name(), updatedFlags)) {
                reply(context, numeric, "The channel flags could not be updated.");
                return;
            }
            if (updatedFlags != flags) {
                if ((updatedFlags & CHAN_FLAG_TOPICSAVE) != 0
                        && (flags & CHAN_FLAG_TOPICSAVE) == 0
                        || (updatedFlags & CHAN_FLAG_FORCETOPIC) != 0
                        && (flags & CHAN_FLAG_FORCETOPIC) == 0) {
                    context.networkState().channel(registration.name())
                            .ifPresent(channel -> store.setChannelSetting(
                                    registration.name(), "topic", channel.topic()));
                }
                if ((updatedFlags & CHAN_FLAG_ENFORCE) != 0
                        && (flags & CHAN_FLAG_ENFORCE) == 0) {
                    P10Channel current = context.networkState().channel(registration.name()).orElse(null);
                    if (current != null) {
                        for (String member : current.memberNumerics()) {
                            context.networkState().userByNumeric(member)
                                    .ifPresent(user -> enforceRegisteredBan(context, user, current));
                        }
                    }
                }
                if ((updatedFlags & CHAN_FLAG_KNOWNONLY) != 0
                        && (flags & CHAN_FLAG_KNOWNONLY) == 0) {
                    P10Channel current = context.networkState().channel(registration.name()).orElse(null);
                    if (current != null) {
                        for (String member : current.memberNumerics()) {
                            context.networkState().userByNumeric(member)
                                    .ifPresent(user -> enforceKnownOnly(context, user, current));
                        }
                    }
                }
                if ((updatedFlags & ChanServStore.CHAN_FLAG_JOINED) != 0
                        && (flags & ChanServStore.CHAN_FLAG_JOINED) == 0) {
                    context.joinChannel(registration.name());
                }
                if ((updatedFlags & CHAN_FLAG_AUTOLIMIT) != 0
                        && (flags & CHAN_FLAG_AUTOLIMIT) == 0) {
                    context.networkState().channel(registration.name())
                            .ifPresent(channel -> updateAutoLimit(context, channel, true));
                }
                reply(context, numeric, "Channel flags for " + registration.name() + " have been updated.");
            } else {
                reply(context, numeric, "No channel flags changed.");
            }
            flags = updatedFlags;
        }
        reply(context, numeric, "Channel flags for " + registration.name() + " are "
                + formatChannelFlags(flags) + " (" + describeChannelFlags(flags) + ").");
    }

    private void autoLimit(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1]) || parts.length > 3) {
            reply(context, numeric, "Usage: AUTOLIMIT <#channel> [<threshold>]");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        int level = username == null ? 0 : accessLevel(registration, username);
        if (level < ACCESS_OP) {
            reply(context, numeric, "You need op access to view the autolimit threshold.");
            return;
        }
        if (parts.length == 3) {
            if (level < ACCESS_MASTER) {
                reply(context, numeric, "You need master access to change the autolimit threshold.");
                return;
            }
            int threshold;
            try {
                threshold = Integer.parseInt(parts[2]);
            } catch (NumberFormatException ex) {
                reply(context, numeric, "Autolimit threshold must be a number from 1 to 32767.");
                return;
            }
            if (threshold < 1 || threshold > ChanServStore.MAX_CHANNEL_AUTOLIMIT) {
                reply(context, numeric, "Autolimit threshold must be a number from 1 to 32767.");
                return;
            }
            store.setChannelAutoLimit(registration.name(), threshold);
            context.networkState().channel(registration.name())
                    .ifPresent(channel -> updateAutoLimit(context, channel, true));
            reply(context, numeric, "Autolimit threshold for " + registration.name()
                    + " is now " + threshold + ".");
            return;
        }
        reply(context, numeric, "Autolimit threshold for " + registration.name()
                + " is " + store.channelAutoLimit(registration.name()) + ".");
    }

    private void addRegisteredChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1]) || parts.length > 4) {
            reply(context, numeric, "Usage: ADDCHAN <#channel> [<founder> [<+flags>]]");
            return;
        }
        String actor = operAccount(context, numeric);
        if (actor == null) {
            return;
        }
        String founder = actor;
        String flagChanges = null;
        if (parts.length >= 3) {
            if (parts[2].startsWith("+") || parts[2].startsWith("-")) {
                flagChanges = parts[2];
                if (parts.length == 4) {
                    reply(context, numeric, "Specify a founder before channel flags.");
                    return;
                }
            } else {
                founder = resolveFounder(parts[2], context);
                if (founder == null) {
                    reply(context, numeric, "Founder must be a registered ChanServ account or authenticated nick.");
                    return;
                }
                if (parts.length == 4) {
                    flagChanges = parts[3];
                }
            }
        }
        long flags = ChanServStore.CHAN_FLAG_JOINED;
        if (flagChanges != null) {
            long parsedFlags = parseFlagChanges(flagChanges, CHAN_FLAGS);
            if (parsedFlags < 0
                    || (parsedFlags & CHAN_FLAG_SUSPENDED) != 0
                    || !onlyChangesAllowed(flagChanges,
                            (store.accountFlags(actor) & USER_FLAG_DEV) != 0
                                    ? CHAN_FLAG_ALL : CHAN_FLAG_USERCONTROL | ChanServStore.CHAN_FLAG_JOINED)) {
                reply(context, numeric, "Invalid or restricted channel flags.");
                return;
            }
            flags = applyFlagChanges(0, flagChanges, CHAN_FLAGS);
        }
        flags |= ChanServStore.CHAN_FLAG_JOINED;
        if (!store.registerChannel(parts[1], founder, Instant.now().getEpochSecond(), flags)) {
            reply(context, numeric, parts[1] + " is already registered.");
            return;
        }
        if ((flags & ChanServStore.CHAN_FLAG_JOINED) != 0) {
            context.networkState().channel(parts[1])
                    .ifPresentOrElse(channel -> joinAndEnforce(context, channel),
                            () -> context.joinChannel(parts[1]));
        }
        reply(context, numeric, parts[1] + " is now registered to " + clean(founder) + ".");
    }

    private String resolveFounder(String requested, ServiceContext context) {
        String account = requested.startsWith("#") ? requested.substring(1) : requested;
        P10User user = context.networkState().userByNick(account).orElse(null);
        if (user != null) {
            account = authenticatedUsers.getOrDefault(user.numeric(), user.accountName());
        }
        return store.accountName(account).orElse(null);
    }

    private void deleteRegisteredChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: DELCHAN <#channel> <reason>");
            return;
        }
        if (operAccount(context, numeric) == null) {
            return;
        }
        String reason = joinParts(parts, 2);
        if (!validAdministrativeReason(reason)) {
            reply(context, numeric, "Reason must be 1-250 characters and contain no control characters.");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if (!store.removeChannel(registration.name())) {
            reply(context, numeric, "The channel registration could not be removed.");
            return;
        }
        context.networkState().channel(registration.name()).ifPresent(channel -> {
            if (channel.memberNumerics().contains(context.serviceNumeric())) {
                context.partChannel(channel.name(), "Channel registration removed: " + reason);
            }
        });
        reply(context, numeric, registration.name() + " is no longer registered.");
    }

    private void renameRegisteredChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3 || !validChannel(parts[1]) || !validChannel(parts[2])) {
            reply(context, numeric, "Usage: RENCHAN <#old-channel> <#new-channel>");
            return;
        }
        if (operAccount(context, numeric) == null) {
            return;
        }
        if (parts[1].equalsIgnoreCase(parts[2])) {
            reply(context, numeric, "The new channel name must be different.");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if (store.channel(parts[2]).isPresent()) {
            reply(context, numeric, parts[2] + " is already registered.");
            return;
        }
        if (!store.renameChannel(registration.name(), parts[2])) {
            reply(context, numeric, "The channel could not be renamed.");
            return;
        }
        context.networkState().channel(registration.name()).ifPresent(channel -> {
            if (channel.memberNumerics().contains(context.serviceNumeric())) {
                context.partChannel(channel.name(), "Channel registration moved to " + parts[2] + ".");
            }
        });
        if ((registration.flags() & ChanServStore.CHAN_FLAG_JOINED) != 0
                && (registration.flags() & CHAN_FLAG_SUSPENDED) == 0) {
            context.joinChannel(parts[2]);
        }
        reply(context, numeric, registration.name() + " has been renamed to " + parts[2] + ".");
    }

    private void suspendChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: SUSPENDCHAN <#channel> <reason>");
            return;
        }
        String actor = operAccount(context, numeric);
        if (actor == null) {
            return;
        }
        String reason = joinParts(parts, 2);
        if (!validAdministrativeReason(reason)) {
            reply(context, numeric, "Reason must be 1-250 characters and contain no control characters.");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if (!store.suspendChannel(registration.name(), actor, reason, Instant.now().getEpochSecond())) {
            reply(context, numeric, registration.name() + " is already suspended.");
            return;
        }
        context.networkState().channel(registration.name()).ifPresent(channel -> {
            if (channel.memberNumerics().contains(context.serviceNumeric())) {
                context.partChannel(channel.name(), "Channel suspended: " + reason);
            }
        });
        reply(context, numeric, registration.name() + " has been suspended.");
    }

    private void unsuspendChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: UNSUSPENDCHAN <#channel> <reason>");
            return;
        }
        if (operAccount(context, numeric) == null) {
            return;
        }
        String reason = joinParts(parts, 2);
        if (!validAdministrativeReason(reason)) {
            reply(context, numeric, "Reason must be 1-250 characters and contain no control characters.");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if (!store.unsuspendChannel(registration.name())) {
            reply(context, numeric, registration.name() + " is not suspended.");
            return;
        }
        if ((registration.flags() & ChanServStore.CHAN_FLAG_JOINED) != 0) {
            context.joinChannel(registration.name());
        }
        reply(context, numeric, registration.name() + " has been unsuspended.");
    }

    private void listSuspendedChannels(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || parts[1].length() > 255) {
            reply(context, numeric, "Usage: SUSPENDCHANLIST <pattern>");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || (store.accountFlags(username) & USER_FLAG_STAFF_PRIVILEGES) == 0) {
            reply(context, numeric, "You need ChanServ staff access to list suspended channels.");
            return;
        }
        Pattern pattern = Pattern.compile("^" + Pattern.quote(parts[1])
                .replace("*", "\\E.*\\Q").replace("?", "\\E.\\Q") + "$",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        List<ChanServStore.SuspendedChannel> channels = store.suspendedChannels().stream()
                .filter(channel -> pattern.matcher(channel.name()).matches())
                .limit(200)
                .toList();
        if (channels.isEmpty()) {
            reply(context, numeric, "No suspended channels match " + clean(parts[1]) + ".");
            return;
        }
        reply(context, numeric, "Suspended channels:");
        for (ChanServStore.SuspendedChannel channel : channels) {
            reply(context, numeric, channel.name() + " (by " + clean(channel.suspendedBy()) + ", "
                    + channel.suspendedAt() + "): " + clean(channel.reason()));
        }
        if (channels.size() == 200) {
            reply(context, numeric, "Additional results omitted.");
        }
    }

    private String operAccount(ServiceContext context, String numeric) {
        String username = authenticatedUsers.get(numeric);
        if (username == null || (store.accountFlags(username) & USER_FLAG_OPER_PRIVILEGES) == 0) {
            reply(context, numeric, "You need ChanServ operator privileges for this command.");
            return null;
        }
        return username;
    }

    private static boolean validAdministrativeReason(String reason) {
        return reason != null && !reason.isBlank() && reason.length() <= 250
                && reason.chars().noneMatch(Character::isISOControl);
    }

    private static long parseFlagChanges(String changes, Map<Character, Long> availableFlags) {
        if (changes.isEmpty()) {
            return -1;
        }
        boolean hasSign = false;
        boolean expectingFlag = true;
        long changedFlags = 0;
        for (char character : changes.toCharArray()) {
            if (character == '+' || character == '-') {
                if (hasSign && expectingFlag) {
                    return -1;
                }
                hasSign = true;
                expectingFlag = true;
            } else if (!hasSign || !availableFlags.containsKey(character)) {
                return -1;
            } else {
                changedFlags |= availableFlags.get(character);
                expectingFlag = false;
            }
        }
        return hasSign && !expectingFlag ? changedFlags : -1;
    }

    private static boolean onlyChangesAllowed(String changes, long allowedFlags) {
        for (char character : changes.toCharArray()) {
            if (character != '+' && character != '-'
                    && (CHAN_FLAGS.get(character) & allowedFlags) == 0) {
                return false;
            }
        }
        return true;
    }

    private static long applyFlagChanges(long flags, String changes, Map<Character, Long> availableFlags) {
        boolean adding = true;
        for (char character : changes.toCharArray()) {
            if (character == '+') {
                adding = true;
            } else if (character == '-') {
                adding = false;
            } else {
                long bit = availableFlags.get(character);
                flags = adding ? flags | bit : flags & ~bit;
            }
        }
        return flags;
    }

    private static String formatChannelFlags(long flags) {
        StringBuilder formatted = new StringBuilder("+");
        for (char character : CHAN_FLAG_ORDER.toCharArray()) {
            if ((flags & CHAN_FLAGS.get(character)) != 0) {
                formatted.append(character);
            }
        }
        return formatted.length() == 1 ? "(none)" : formatted.toString();
    }

    private static String describeChannelFlags(long flags) {
        List<String> descriptions = new ArrayList<>();
        for (char character : CHAN_FLAG_ORDER.toCharArray()) {
            if ((flags & CHAN_FLAGS.get(character)) != 0) {
                descriptions.add(switch (character) {
                    case 'a' -> "+a AUTOOP";
                    case 'b' -> "+b BITCH";
                    case 'c' -> "+c AUTOLIMIT";
                    case 'e' -> "+e ENFORCE";
                    case 'f' -> "+f FORCETOPIC";
                    case 'g' -> "+g AUTOVOICE";
                    case 'h' -> "+h ACHIEVEMENTS";
                    case 'i' -> "+i INFO";
                    case 'j' -> "+j JOINED";
                    case 'k' -> "+k KNOWNONLY";
                    case 'p' -> "+p PROTECT";
                    case 's' -> "+s NOINFO";
                    case 't' -> "+t TOPICSAVE";
                    case 'v' -> "+v VOICEALL";
                    case 'w' -> "+w WELCOME";
                    case 'z' -> "+z SUSPENDED";
                    default -> throw new IllegalStateException("Unknown channel flag: " + character);
                });
            }
        }
        return descriptions.isEmpty() ? "no flags" : String.join(", ", descriptions);
    }

    private void channelModes(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: CHANMODE <#channel> [<modes> [<limit>] [<key>]]");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        int level = username == null ? 0 : accessLevel(channel, username);
        if (level < ACCESS_OP) {
            reply(context, numeric, "You need op access to view channel modes.");
            return;
        }
        if (parts.length == 2) {
            reply(context, numeric, channel.name() + " modes: "
                    + formatModePolicy(store.channelModePolicy(channel.name()).orElse(null)) + ".");
            return;
        }
        if (level < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to change channel modes.");
            return;
        }

        String modeText = parts[2];
        List<String> arguments = new ArrayList<>();
        if (parts.length == 4) {
            for (String argument : parts[3].split("\\s+")) {
                if (!argument.isBlank()) {
                    arguments.add(argument);
                }
            }
        }
        ParsedModePolicy policy;
        try {
            policy = parseModePolicy(modeText, arguments);
        } catch (IllegalArgumentException ex) {
            reply(context, numeric, ex.getMessage());
            return;
        }
        if ((channel.flags() & CHAN_FLAG_AUTOLIMIT) != 0
                && (policy.forcedModes().contains("l") || policy.deniedModes().contains("l"))) {
            reply(context, numeric, "Disable AUTOLIMIT before adding a fixed +l/-l CHANMODE policy.");
            return;
        }
        store.setChannelModePolicy(channel.name(), policy.forcedModes(), policy.deniedModes(),
                policy.key(), policy.limit());
        context.networkState().channel(channel.name()).ifPresent(current -> enforceChannelModes(context, current));
        reply(context, numeric, "Channel mode policy for " + channel.name() + " is now "
                + formatModePolicy(new ChanServStore.ChannelModePolicy(
                        policy.forcedModes(), policy.deniedModes(), policy.key(), policy.limit())) + ".");
    }

    private void chanlev(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: CHANLEV <#channel> [<account> [<+flags|-flags>]]");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String actor = authenticatedUsers.get(numeric);
        if (actor == null) {
            reply(context, numeric, "You must log in before using CHANLEV.");
            return;
        }
        if (parts.length == 2) {
            if (!canViewChanLev(channel, actor)) {
                reply(context, numeric, "You need channel access to view CHANLEV.");
                return;
            }
            reply(context, numeric, "Access for " + channel.name() + ": "
                    + clean(channel.founder()) + " (founder, +n)");
            int count = 0;
            List<ChanServStore.AccessEntry> entries = new ArrayList<>(store.accessList(channel.name()));
            entries.sort(java.util.Comparator.comparingInt(
                    (ChanServStore.AccessEntry entry) -> rank(entry.level())).reversed());
            for (ChanServStore.AccessEntry entry : entries) {
                if (count++ == MAX_ACCESS_LIST) {
                    reply(context, numeric, "Additional access entries omitted.");
                    break;
                }
                long flags = flagsForLevel(rank(entry.level())) | entry.flags();
                if (!actor.equalsIgnoreCase(entry.account())) {
                    flags &= ~PERSONAL_FLAGS;
                }
                reply(context, numeric, clean(entry.account()) + " (" + formatChanLevFlags(flags) + ")");
            }
            return;
        }
        String target = resolveAccount(context, parts[2]);
        if (target == null) {
            reply(context, numeric, "No ChanServ account exists for " + clean(parts[2]) + ".");
            return;
        }
        int actorLevel = accessLevel(channel, actor);
        int oldLevel = accessLevel(channel, target);
        long oldFlags = flagsForLevel(oldLevel) | store.accessFlags(channel.name(), target);
        if (parts.length == 3) {
            if (!actor.equalsIgnoreCase(target) && !canViewChanLev(channel, actor)) {
                reply(context, numeric, "You need channel access to view CHANLEV.");
                return;
            }
            long visibleFlags = actor.equalsIgnoreCase(target) ? oldFlags : oldFlags & ~PERSONAL_FLAGS;
            reply(context, numeric, clean(target) + " on " + channel.name() + ": "
                    + formatChanLevFlags(visibleFlags));
            return;
        }
        if (parts.length != 4) {
            reply(context, numeric, "Usage: CHANLEV <#channel> [<account> [<+flags|-flags>]]");
            return;
        }

        Long changes = parseChanLevChanges(parts[3]);
        if (changes == null) {
            reply(context, numeric, "Invalid CHANLEV flags. Use letters prefixed with + or -.");
            return;
        }
        long changedFlags = changes;
        long newFlags = oldFlags;
        boolean adding = true;
        for (char character : parts[3].toCharArray()) {
            if (character == '+') {
                adding = true;
            } else if (character == '-') {
                adding = false;
            } else {
                long bit = CHANLEV_FLAGS.get(character);
                newFlags = adding ? newFlags | bit : newFlags & ~bit;
            }
        }
        boolean self = actor.equalsIgnoreCase(target);
        boolean ownerAutoFlagChange = actorLevel >= ACCESS_OWNER
                && oldLevel >= ACCESS_OWNER
                && (changedFlags & ~(FLAG_AUTOHALFOP | FLAG_AUTOADMIN | FLAG_AUTOOWNER)) == 0;
        if (((newFlags ^ oldFlags) & FLAG_OWNER) != 0) {
            reply(context, numeric, "Use GIVEOWNER to change owner access.");
            return;
        }
        if (!self && ((newFlags ^ oldFlags) & FLAG_MASTER) != 0 && actorLevel < ACCESS_FOUNDER) {
            reply(context, numeric, "Only the founder or an owner can change master access.");
            return;
        }

        if (self) {
            long added = newFlags & ~oldFlags;
            long removedPunishments = (oldFlags & ~newFlags) & PUNISH_FLAGS;
            if ((added & ~PERSONAL_FLAGS) != 0 || removedPunishments != 0) {
                reply(context, numeric,
                        "You may only add personal flags or remove your own non-punishment flags.");
                return;
            }
        } else {
            if (actorLevel < ACCESS_MASTER) {
                reply(context, numeric, "You need master access to change another user's flags.");
                return;
            }
            if (target.equalsIgnoreCase(channel.founder())) {
                reply(context, numeric, "The founder's access cannot be changed here.");
                return;
            }
            if (oldLevel >= actorLevel && !ownerAutoFlagChange) {
                reply(context, numeric, "You cannot change flags for a user with equal or higher access.");
                return;
            }
            if ((changedFlags & PERSONAL_FLAGS) != 0) {
                reply(context, numeric, "Personal flags can only be changed by their account owner.");
                return;
            }
        }

        long sanitizedFlags = sanitizeChanLevFlags(newFlags);
        int newLevel = accessLevelFromFlags(sanitizedFlags, channel, target);
        store.setChanLev(channel.name(), target, storedLevel(newLevel), sanitizedFlags);
        P10Channel current = context.networkState().channel(channel.name()).orElse(null);
        if (current != null) {
            for (String member : current.memberNumerics()) {
                if (target.equalsIgnoreCase(authenticatedUsers.get(member))) {
                    P10User user = context.networkState().userByNumeric(member).orElse(null);
                    if (user != null) {
                        applyStoredAccess(context, user, current);
                    }
                }
            }
        }
        reply(context, numeric, "Flags for " + clean(target) + " on " + channel.name() + " are now "
                + formatChanLevFlags(sanitizedFlags) + ".");
    }

    private boolean canViewChanLev(ChanServStore.RegisteredChannel channel, String username) {
        return accessLevel(channel, username) >= ACCESS_VOICE
                || (store.accessFlags(channel.name(), username) & FLAG_KNOWN) != 0;
    }

    private String resolveAccount(ServiceContext context, String value) {
        String account = store.accountName(value).orElse(null);
        if (account != null) {
            return account;
        }
        P10User online = context.networkState().userByNick(value).orElse(null);
        return online == null ? null : authenticatedUsers.get(online.numeric());
    }

    private static Long parseChanLevChanges(String input) {
        if (input.isEmpty()) {
            return null;
        }
        boolean signed = false;
        boolean expectingFlag = true;
        boolean hasFlag = false;
        long changedFlags = 0;
        for (char character : input.toCharArray()) {
            if (character == '+' || character == '-') {
                if (signed && expectingFlag) {
                    return null;
                }
                signed = true;
                expectingFlag = true;
                continue;
            }
            if (!signed || !CHANLEV_FLAGS.containsKey(character)) {
                return null;
            }
            hasFlag = true;
            expectingFlag = false;
            changedFlags |= CHANLEV_FLAGS.get(character);
        }
        return hasFlag && !expectingFlag ? changedFlags : null;
    }

    private static long flagsForLevel(int level) {
        if (level >= ACCESS_OWNER) {
            return FLAG_OWNER;
        }
        if (level >= ACCESS_MASTER) {
            return FLAG_MASTER;
        }
        if (level >= ACCESS_OP) {
            return FLAG_OP;
        }
        if (level >= ACCESS_HALFOP) {
            return FLAG_HALFOP;
        }
        return level >= ACCESS_VOICE ? FLAG_VOICE : 0;
    }

    private static int accessLevelFromFlags(
            long flags, ChanServStore.RegisteredChannel channel, String username) {
        if ((flags & FLAG_OWNER) != 0) {
            return channel.founder().equalsIgnoreCase(username) ? ACCESS_FOUNDER : ACCESS_OWNER;
        }
        if ((flags & FLAG_MASTER) != 0) {
            return ACCESS_MASTER;
        }
        if ((flags & FLAG_OP) != 0) {
            return ACCESS_OP;
        }
        if ((flags & FLAG_HALFOP) != 0) {
            return ACCESS_HALFOP;
        }
        return (flags & FLAG_VOICE) != 0 ? ACCESS_VOICE : 0;
    }

    private static long sanitizeChanLevFlags(long flags) {
        if ((flags & (FLAG_MASTER | FLAG_OWNER)) != 0) {
            flags &= ~PUNISH_FLAGS;
        }
        if ((flags & FLAG_DENY) != 0) {
            flags &= ~FLAG_OP;
        }
        if ((flags & FLAG_QUIET) != 0) {
            flags &= ~FLAG_VOICE;
        }
        if ((flags & FLAG_PROTECT) != 0) {
            flags &= ~(FLAG_AUTOOP | FLAG_AUTOVOICE);
        }
        if ((flags & FLAG_HALFOP) == 0) {
            flags &= ~FLAG_AUTOHALFOP;
        }
        if ((flags & FLAG_MASTER) == 0) {
            flags &= ~FLAG_AUTOADMIN;
        }
        if ((flags & FLAG_OWNER) == 0) {
            flags &= ~FLAG_AUTOOWNER;
        }
        if ((flags & FLAG_OP) == 0) {
            flags &= ~FLAG_AUTOOP;
        }
        if ((flags & FLAG_VOICE) == 0 || (flags & FLAG_AUTOOP) != 0) {
            flags &= ~FLAG_AUTOVOICE;
        }
        if ((flags & (FLAG_OP | FLAG_VOICE)) == 0) {
            flags &= ~FLAG_PROTECT;
        }
        if ((flags & (ROLE_FLAGS | FLAG_KNOWN)) == 0) {
            flags &= ~(PERSONAL_FLAGS | FLAG_TOPIC);
        }
        return flags;
    }

    private static String formatChanLevFlags(long flags) {
        if (flags == 0) {
            return "(none)";
        }
        StringBuilder result = new StringBuilder("+");
        for (char character : CHANLEV_FLAG_ORDER.toCharArray()) {
            if ((flags & CHANLEV_FLAGS.get(character)) != 0) {
                result.append(character);
            }
        }
        return result.toString();
    }

    private void access(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: ACCESS <#channel> [<account> <voice|halfop|op|master|none>]");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (parts.length == 2) {
            if (username == null || accessLevel(channel, username) < ACCESS_MASTER) {
                reply(context, numeric, "You need master access to view the access list.");
                return;
            }
            reply(context, numeric, "Access for " + channel.name() + ": "
                    + clean(channel.founder()) + " (founder)");
            int count = 0;
            List<ChanServStore.AccessEntry> entries = new ArrayList<>(store.accessList(channel.name()));
            entries.sort(java.util.Comparator.comparingInt((ChanServStore.AccessEntry entry) -> rank(entry.level()))
                    .reversed());
            for (ChanServStore.AccessEntry entry : entries) {
                if (count++ == MAX_ACCESS_LIST) {
                    reply(context, numeric, "Additional access entries omitted.");
                    break;
                }
                reply(context, numeric, clean(entry.account()) + " ("
                        + accessName(rank(entry.level())) + ")");
            }
            return;
        }
        if (parts.length < 4) {
            reply(context, numeric, "Usage: ACCESS <#channel> <account> <voice|halfop|op|master|none>");
            return;
        }
        if (username == null || accessLevel(channel, username) < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to change the access list.");
            return;
        }
        String target = parts[2];
        if (!validAccount(target) || target.equalsIgnoreCase(channel.founder())) {
            reply(context, numeric, "The founder's access cannot be changed here.");
            return;
        }
        int level = parseAccessLevel(parts[3]);
        int actorLevel = accessLevel(channel, username);
        if (level < 0 || level == ACCESS_OWNER) {
            reply(context, numeric, level == ACCESS_OWNER
                    ? "Use GIVEOWNER to promote a channel master to owner."
                    : "Invalid access level.");
            return;
        }
        if (level >= ACCESS_MASTER && actorLevel < ACCESS_FOUNDER) {
            reply(context, numeric, "Invalid access level or insufficient privileges.");
            return;
        }
        if (level > 0 && !store.accountExists(target)) {
            reply(context, numeric, "No ChanServ account exists for " + clean(target) + ".");
            return;
        }
        int oldLevel = rank(store.accessLevel(channel.name(), target));
        if (!target.equalsIgnoreCase(username)
                && (oldLevel > actorLevel || oldLevel == actorLevel && actorLevel < ACCESS_OWNER)) {
            reply(context, numeric, "You cannot change access for a user with equal or higher access than yourself.");
            return;
        }
        updateAccessLevel(channel.name(), target, level);
        P10Channel current = context.networkState().channel(channel.name()).orElse(null);
        if (current != null) {
            for (String memberNumeric : current.memberNumerics()) {
                if (target.equalsIgnoreCase(authenticatedUsers.get(memberNumeric))) {
                    applyChangedAccess(context, memberNumeric, channel.name(), oldLevel, level);
                }
            }
        }
        reply(context, numeric, "Access for " + clean(target) + " on " + channel.name()
                + (level == 0 ? " was removed." : " set to " + accessName(level) + "."));
    }

    private void giveOwner(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3 || !validChannel(parts[1]) || !validAccount(parts[2])) {
            reply(context, numeric, "Usage: GIVEOWNER <#channel> <account> [<confirmation-code>]");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        String actor = authenticatedUsers.get(numeric);
        if (channel == null || actor == null || accessLevel(channel, actor) < ACCESS_FOUNDER) {
            reply(context, numeric, "GIVEOWNER requires founder or owner access on a registered channel.");
            return;
        }
        String target = store.accountName(parts[2]).orElse(null);
        if (target == null) {
            reply(context, numeric, "No ChanServ account exists for " + clean(parts[2]) + ".");
            return;
        }
        int targetLevel = accessLevel(channel, target);
        if (targetLevel != ACCESS_MASTER) {
            reply(context, numeric, "GIVEOWNER can only promote an existing channel master who is not already an owner.");
            return;
        }

        long now = Instant.now().getEpochSecond();
        if (parts.length < 4) {
            String token = Long.toUnsignedString(RANDOM.nextLong(), 16);
            pendingOwnerGrants.put(numeric,
                    new OwnerGrant(channel.name(), actor, target, token, now + 300));
            reply(context, numeric, "WARNING: this grants full channel ownership to " + clean(target)
                    + ". Confirm within five minutes with: GIVEOWNER " + channel.name() + " " + target + " " + token);
            return;
        }

        OwnerGrant pending = pendingOwnerGrants.remove(numeric);
        if (pending == null || pending.expiresAt() < now
                || !pending.channel().equalsIgnoreCase(channel.name())
                || !pending.actorAccount().equalsIgnoreCase(actor)
                || !pending.targetAccount().equalsIgnoreCase(target)
                || !pending.token().equalsIgnoreCase(parts[3])
                || accessLevel(channel, target) != ACCESS_MASTER) {
            reply(context, numeric, "The confirmation code is invalid or expired. Start again with GIVEOWNER.");
            return;
        }

        updateAccessLevel(channel.name(), target, ACCESS_OWNER);
        applyAccessToOnlineUser(context, channel.name(), target, targetLevel, ACCESS_OWNER);
        reply(context, numeric, target + " is now an owner of " + channel.name() + ".");
    }

    private void requestOwner(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: REQUESTOWNER <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        String username = authenticatedUsers.get(numeric);
        if (channel == null || username == null) {
            reply(context, numeric, channel == null
                    ? parts[1] + " is not registered."
                    : "You must log in before requesting channel ownership.");
            return;
        }
        int requesterLevel = accessLevel(channel, username);
        if (requesterLevel < ACCESS_MASTER) {
            reply(context, numeric, "REQUESTOWNER requires at least master access.");
            return;
        }
        int highestLevel = 0;
        for (ChanServStore.AccessEntry entry : store.accessList(channel.name())) {
            int entryLevel = rank(entry.level());
            if (entryLevel >= ACCESS_OWNER) {
                reply(context, numeric, "This channel already has an owner.");
                return;
            }
            highestLevel = Math.max(highestLevel, entryLevel);
        }
        if (requesterLevel < highestLevel) {
            reply(context, numeric, "You cannot request ownership while another user has higher channel access.");
            return;
        }
        updateAccessLevel(channel.name(), username, ACCESS_OWNER);
        applyAccessToOnlineUser(context, channel.name(), username, requesterLevel, ACCESS_OWNER);
        pendingOwnerGrants.remove(numeric);
        reply(context, numeric, "Owner access has been granted to " + username + " on " + channel.name() + ".");
    }

    private void applyAccessToOnlineUser(
            ServiceContext context, String channelName, String username, int oldLevel, int newLevel) {
        P10Channel current = context.networkState().channel(channelName).orElse(null);
        if (current == null) {
            return;
        }
        for (String memberNumeric : current.memberNumerics()) {
            if (username.equalsIgnoreCase(authenticatedUsers.get(memberNumeric))) {
                applyChangedAccess(context, memberNumeric, channelName, oldLevel, newLevel);
            }
        }
    }

    private void updateAccessLevel(String channel, String username, int level) {
        if (level == 0) {
            store.setAccessLevel(channel, username, 0);
            return;
        }
        long flags = (store.accessFlags(channel, username) & ~ROLE_FLAGS) | flagsForLevel(level);
        flags = sanitizeChanLevFlags(flags);
        store.setChanLev(channel, username, storedLevel(level), flags);
    }

    private void invite(ServiceContext context, String numeric, String[] parts) {
        String username = authenticatedUsers.get(numeric);
        if (username == null) {
            reply(context, numeric, "You must log in before requesting an invite.");
            return;
        }
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (user == null) {
            reply(context, numeric, "Your user is no longer online.");
            return;
        }

        List<P10Channel> channels;
        if (parts.length >= 2) {
            P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
            if (channel == null || store.channel(parts[1]).isEmpty()) {
                reply(context, numeric, parts[1] + " is not a registered channel currently on the network.");
                return;
            }
            channels = List.of(channel);
        } else {
            channels = context.networkState().channels();
        }

        int invited = 0;
        for (P10Channel channel : channels) {
            ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
            if (registration == null
                    || (registration.flags() & CHAN_FLAG_SUSPENDED) != 0
                    || channel.memberNumerics().contains(numeric)
                    || accessLevel(registration, username) < ACCESS_VOICE
                            && (store.accessFlags(channel.name(), username) & FLAG_KNOWN) == 0) {
                continue;
            }
            context.inviteUser(channel.name(), numeric);
            invited++;
        }
        reply(context, numeric, invited == 0 ? "No eligible channels need an invite."
                : invited == 1 ? "You have been invited to one channel."
                        : "You have been invited to " + invited + " channels.");
    }

    private void inviteAutomatically(ServiceContext context, String numeric, String username) {
        for (P10Channel channel : context.networkState().channels()) {
            if (channel.memberNumerics().contains(numeric) || isChannelSuspended(channel.name())) {
                continue;
            }
            long flags = store.accessFlags(channel.name(), username);
            if ((flags & (FLAG_AUTOINVITE | FLAG_KNOWN)) == (FLAG_AUTOINVITE | FLAG_KNOWN)
                    && (flags & FLAG_BANNED) == 0
                    && store.channel(channel.name()).isPresent()) {
                context.inviteUser(channel.name(), numeric);
            }
        }
    }

    private void addUser(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 4) {
            reply(context, numeric, "Usage: ADDUSER <#channel> <account> <voice|halfop|op|master>");
            return;
        }
        String[] accessParts = {"ACCESS", parts[1], parts[2], parts[3]};
        access(context, numeric, accessParts);
    }

    private void removeUser(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3) {
            reply(context, numeric, "Usage: REMOVEUSER <#channel> <account>");
            return;
        }
        String[] accessParts = {"ACCESS", parts[1], parts[2], "none"};
        access(context, numeric, accessParts);
    }

    private void memberMode(ServiceContext context, String numeric, String command, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: " + command + " <#channel> [<nick>]");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null) {
            reply(context, numeric, "You must log in before using " + command + ".");
            return;
        }
        String sourceNick = context.networkState().userByNumeric(numeric).map(P10User::nick).orElse("");
        boolean self = parts.length < 3 || sourceNick.equalsIgnoreCase(parts[2]);
        P10User target = self
                ? context.networkState().userByNumeric(numeric).orElse(null)
                : context.networkState().userByNick(parts[2]).orElse(null);
        P10Channel current = context.networkState().channel(channel.name()).orElse(null);
        if (target == null || current == null || !current.memberNumerics().contains(target.numeric())) {
            reply(context, numeric, "The target must be on " + channel.name() + ".");
            return;
        }
        int actorLevel = accessLevel(channel, username);
        int required = command.endsWith("OP") ? ACCESS_OP : ACCESS_VOICE;
        if (actorLevel < required || (!self && actorLevel < ACCESS_MASTER)) {
            reply(context, numeric, "You do not have enough access to use " + command + ".");
            return;
        }
        char mode = command.endsWith("OP") ? 'o' : 'v';
        boolean enabled = command.equals("OP") || command.equals("VOICE");
        if (!enabled && isService(context, target)) {
            reply(context, numeric, "Service users are protected from status removal.");
            return;
        }
        context.setChannelMemberMode(channel.name(), target.numeric(), mode, enabled);
        reply(context, numeric, enabled
                ? target.nick() + " has been granted " + accessName(mode == 'o' ? ACCESS_OP : ACCESS_VOICE) + "."
                : target.nick() + " has had " + accessName(mode == 'o' ? ACCESS_OP : ACCESS_VOICE) + " removed.");
    }

    private void extendedMemberMode(ServiceContext context, String numeric, String command, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: " + command + " <#channel> [<nick>]");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if (!extendedModes) {
            reply(context, numeric, "Extended channel modes are disabled.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        int actorLevel = username == null ? 0 : accessLevel(registration, username);
        int required = command.endsWith("OWNER") ? ACCESS_FOUNDER
                : command.endsWith("ADMIN") ? ACCESS_MASTER : ACCESS_OP;
        if (actorLevel < required) {
            reply(context, numeric, "You do not have enough access to use " + command + ".");
            return;
        }
        String sourceNick = context.networkState().userByNumeric(numeric).map(P10User::nick).orElse("");
        boolean self = parts.length < 3 || sourceNick.equalsIgnoreCase(parts[2]);
        P10User target = self
                ? context.networkState().userByNumeric(numeric).orElse(null)
                : context.networkState().userByNick(parts[2]).orElse(null);
        P10Channel current = context.networkState().channel(registration.name()).orElse(null);
        if (target == null || current == null || !current.memberNumerics().contains(target.numeric())) {
            reply(context, numeric, "The target must be on " + registration.name() + ".");
            return;
        }
        String targetAccount = authenticatedUsers.get(target.numeric());
        if (targetAccount == null) {
            reply(context, numeric, "The target must be authenticated to a ChanServ account.");
            return;
        }
        if (targetAccount.equalsIgnoreCase(registration.founder()) && command.startsWith("DE")) {
            reply(context, numeric, "The registered founder's status cannot be removed.");
            return;
        }
        int targetLevel = accessLevel(registration, targetAccount);
        boolean founderActor = username.equalsIgnoreCase(registration.founder());
        boolean mayDemoteEqualAdmin = command.equals("DEADMIN") && actorLevel >= ACCESS_MASTER;
        boolean mayDemoteOwnerAsFounder = command.equals("DEOWNER") && founderActor
                && targetLevel == ACCESS_OWNER;
        if (!self && (targetLevel > actorLevel && !mayDemoteOwnerAsFounder
                || targetLevel == actorLevel && !mayDemoteEqualAdmin && !mayDemoteOwnerAsFounder)) {
            reply(context, numeric, "You cannot change the status of an account with equal or higher access.");
            return;
        }
        boolean enabled = command.equals("OWNER") || command.equals("ADMIN") || command.equals("HALFOP");
        if (!enabled && isService(context, target)) {
            reply(context, numeric, "Service users are protected from status removal.");
            return;
        }
        int newLevel = switch (command) {
            case "OWNER" -> ACCESS_OWNER;
            case "DEOWNER" -> ACCESS_MASTER;
            case "ADMIN" -> ACCESS_MASTER;
            case "DEADMIN" -> ACCESS_OP;
            case "HALFOP" -> ACCESS_HALFOP;
            case "DEHALFOP" -> ACCESS_VOICE;
            default -> throw new IllegalStateException("Unsupported extended status command");
        };
        updateAccessLevel(registration.name(), targetAccount, newLevel);
        applyChangedAccess(context, target.numeric(), registration.name(), targetLevel, newLevel);
        reply(context, numeric, target.nick() + (enabled ? " has been granted " : " has had ")
                + command.substring(command.startsWith("DE") ? 2 : 0).toLowerCase(Locale.ROOT) + ".");
    }

    private void clearMemberModes(ServiceContext context, String numeric, String command, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: " + command + " <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if ((registration.flags() & CHAN_FLAG_SUSPENDED) != 0) {
            reply(context, numeric, registration.name() + " is suspended.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        long accessFlags = username == null ? 0 : store.accessFlags(registration.name(), username);
        if (username == null || accessLevel(registration, username) < ACCESS_MASTER
                && (accessFlags & FLAG_TOPIC) == 0) {
            reply(context, numeric, "You need master or topic access to use " + command + ".");
            return;
        }
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        if (channel == null) {
            reply(context, numeric, registration.name() + " is not currently on the network.");
            return;
        }
        char mode = command.equals("DEOPALL") ? 'o' : 'v';
        int changed = 0;
        for (String member : channel.memberNumerics()) {
            P10User target = context.networkState().userByNumeric(member).orElse(null);
            if (member.equals(context.serviceNumeric())
                    || mode == 'o' && target != null && isService(context, target)
                    || !channel.memberModes().getOrDefault(member, Set.of()).contains(mode)) {
                continue;
            }
            context.setChannelMemberMode(channel.name(), member, mode, false);
            changed++;
        }
        reply(context, numeric, command + " removed " + mode + " from " + changed
                + (changed == 1 ? " member." : " members."));
    }

    private void addBan(ServiceContext context, String numeric, String[] parts, boolean temporary) {
        if (parts.length < (temporary ? 4 : 3) || !validChannel(parts[1])) {
            reply(context, numeric, temporary
                    ? "Usage: TEMPBAN <#channel> <mask> <duration> [<reason>]"
                    : "Usage: BAN <#channel> <nick!ident@host> [<reason>]");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to add a channel ban.");
            return;
        }
        String mask = parts[2];
        P10User target = context.networkState().userByNick(mask).orElse(null);
        if (target != null) {
            mask = userMask(target);
        }
        if (!validBanMask(mask)) {
            reply(context, numeric, "Provide a nick or a valid nick!ident@host ban mask.");
            return;
        }
        long now = Instant.now().getEpochSecond();
        long expiresAt = 0;
        String reason;
        if (temporary) {
            String durationAndReason = parts[3];
            int separator = durationAndReason.indexOf(' ');
            String durationText = separator < 0
                    ? durationAndReason : durationAndReason.substring(0, separator);
            long durationSeconds = parseBanDuration(durationText);
            if (durationSeconds < 1 || durationSeconds > 400_000_000L) {
                reply(context, numeric, "Invalid duration. Use a value such as 30m, 2h, 3d, or 1w.");
                return;
            }
            expiresAt = now + durationSeconds;
            reason = separator < 0 ? "Banned by ChanServ"
                    : durationAndReason.substring(separator + 1).trim();
        } else {
            reason = parts.length > 3 ? joinParts(parts, 3) : "Banned by ChanServ";
        }
        if (reason.length() > 300 || reason.chars().anyMatch(Character::isISOControl)) {
            reply(context, numeric, "Ban reason must be at most 300 characters and contain no control characters.");
            return;
        }
        if (!store.addChannelBan(registration.name(), mask, username, reason, now, expiresAt)) {
            reply(context, numeric, "That ban is already registered.");
            return;
        }
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        if (channel != null && serviceCanManageMembers(context, channel)) {
            addLiveBan(context, channel, mask);
            for (String member : channel.memberNumerics()) {
                if (member.equals(context.serviceNumeric())) {
                    continue;
                }
                P10User user = context.networkState().userByNumeric(member).orElse(null);
                if (user != null && matchesBan(mask, user)) {
                    context.kickUser(channel.name(), member, reason);
                }
            }
            reply(context, numeric, (temporary ? "Temporary" : "Persistent")
                    + " ban added and applied on " + registration.name() + ".");
        } else {
            reply(context, numeric, (temporary ? "Temporary" : "Persistent")
                    + " ban saved; ChanServ will apply it when it can manage the channel.");
        }
    }

    private void listBans(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: BANLIST <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_OP) {
            reply(context, numeric, "You need op access to view the ban list.");
            return;
        }
        List<ChanServStore.ChannelBan> bans = store.channelBans(registration.name());
        P10Channel current = context.networkState().channel(registration.name()).orElse(null);
        List<String> liveBans = current == null ? List.of()
                : current.modeParameters().getOrDefault('b', List.of());
        if (bans.isEmpty() && liveBans.isEmpty()) {
            reply(context, numeric, registration.name() + " has no bans.");
            return;
        }
        reply(context, numeric, "Bans on " + registration.name() + " (persistent/live):");
        int shown = 0;
        for (ChanServStore.ChannelBan ban : bans) {
            if (shown++ == 50) {
                reply(context, numeric, "Additional bans omitted.");
                return;
            }
            String kind = ban.expiresAt() == 0 ? "[persistent]"
                    : "[temporary until " + ban.expiresAt() + "]";
            reply(context, numeric, kind + " " + ban.mask() + " (set by " + clean(ban.setBy()) + "): "
                    + clean(ban.reason()));
        }
        for (String mask : liveBans) {
            if (bans.stream().anyMatch(ban -> ban.mask().equalsIgnoreCase(mask))) {
                continue;
            }
            if (shown++ == 50) {
                reply(context, numeric, "Additional bans omitted.");
                return;
            }
            reply(context, numeric, "[live] " + clean(mask));
        }
    }

    private void removeBan(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 3 || !validChannel(parts[1]) || !validBanMask(parts[2])) {
            reply(context, numeric, "Usage: BANDEL <#channel> <nick!ident@host>");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_OP) {
            reply(context, numeric, "You need op access to remove bans.");
            return;
        }
        int level = accessLevel(registration, username);
        boolean persistent = store.channelBans(registration.name()).stream()
                .anyMatch(ban -> ban.mask().equalsIgnoreCase(parts[2]));
        if (persistent && level < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to remove a persistent ban.");
            return;
        }
        boolean removed = persistent && store.removeChannelBan(registration.name(), parts[2]);
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        boolean live = channel != null
                && channel.modeParameters().getOrDefault('b', List.of()).stream()
                        .anyMatch(mask -> mask.equalsIgnoreCase(parts[2]));
        if (live) {
            if (serviceCanManageMembers(context, channel)) {
                context.setChannelModes(channel.name(), "-b", List.of(parts[2]));
                removed = true;
            } else if (removed) {
                reply(context, numeric, "Persistent ban removed, but ChanServ cannot remove the live mode yet.");
                return;
            } else {
                reply(context, numeric, "ChanServ must be opped on the channel to remove the live ban.");
                return;
            }
        }
        reply(context, numeric, removed ? "Ban removed from " + registration.name() + "."
                : "That ban was not found.");
    }

    private void unbanSelf(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: UNBANME <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (registration == null || user == null) {
            reply(context, numeric, registration == null ? parts[1] + " is not registered."
                    : "Your network user is not available.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_OP) {
            reply(context, numeric, "You need op access to use UNBANME.");
            return;
        }
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        if (channel == null || !serviceCanManageMembers(context, channel)) {
            reply(context, numeric, "ChanServ must be opped on the channel to remove bans.");
            return;
        }
        int removed = 0;
        for (String mask : channel.modeParameters().getOrDefault('b', List.of())) {
            if (validBanMask(mask) && matchesBan(mask, user)) {
                context.setChannelModes(channel.name(), "-b", List.of(mask));
                removed++;
            }
        }
        boolean persistentMatch = store.channelBans(registration.name()).stream()
                .anyMatch(ban -> matchesBan(ban.mask(), user));
        if (removed == 0) {
            reply(context, numeric, persistentMatch
                    ? "A persistent ban matches you; ask a channel master to remove it."
                    : "No live bans match you.");
        } else {
            reply(context, numeric, "Removed " + removed + (removed == 1 ? " live ban matching you."
                    : " live bans matching you.") + (persistentMatch ? " Persistent bans remain in force." : ""));
        }
    }

    private void clearBans(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: BANCLEAR <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to clear bans.");
            return;
        }
        int removed = store.channelBans(registration.name()).size();
        store.removeAllChannelBans(registration.name());
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        List<String> liveBans = channel == null ? List.of() : channel.modeParameters().getOrDefault('b', List.of());
        if (channel != null && serviceCanManageMembers(context, channel)) {
            for (String mask : liveBans) {
                context.setChannelModes(channel.name(), "-b", List.of(mask));
            }
        }
        reply(context, numeric, "Cleared " + removed + (removed == 1 ? " persistent ban."
                : " persistent bans.") + (liveBans.isEmpty() || channel != null && serviceCanManageMembers(context, channel)
                        ? "" : " Live channel bans remain until ChanServ is opped."));
    }

    private void enforceRegisteredBan(ServiceContext context, P10User user, P10Channel channel) {
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        enforceRegisteredBan(context, user, channel, registration);
    }

    private void enforceRegisteredBan(ServiceContext context, P10User user, P10Channel channel,
            ChanServStore.RegisteredChannel registration) {
        P10Channel current = context.networkState().channel(channel.name()).orElse(null);
        if (user.numeric().equals(context.serviceNumeric()) || current == null
                || !current.memberNumerics().contains(user.numeric())
                || !serviceCanManageMembers(context, current)
                || registration == null
                || (registration.flags() & (CHAN_FLAG_ENFORCE | CHAN_FLAG_SUSPENDED)) != CHAN_FLAG_ENFORCE) {
            return;
        }
        for (ChanServStore.ChannelBan ban : store.channelBans(current.name())) {
            if (ban.expiresAt() != 0 && ban.expiresAt() <= Instant.now().getEpochSecond()) {
                continue;
            }
            if (!matchesBan(ban.mask(), user)) {
                continue;
            }
            addLiveBan(context, current, ban.mask());
            context.kickUser(current.name(), user.numeric(), ban.reason());
            return;
        }
    }

    private void expireChannelBans(ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        for (ChanServStore.ExpiredChannelBan expired : store.expiredChannelBans(now)) {
            P10Channel channel = context.networkState().channel(expired.channel()).orElse(null);
            if (channel == null) {
                continue;
            }
            String processingKey = expired.channel().toLowerCase(Locale.ROOT) + "\0"
                    + expired.ban().mask().toLowerCase(Locale.ROOT);
            if (!processingExpiredBans.add(processingKey)) {
                continue;
            }
            try {
                String liveMask = channel.modeParameters().getOrDefault('b', List.of()).stream()
                        .filter(mask -> mask.equalsIgnoreCase(expired.ban().mask()))
                        .findFirst().orElse(null);
                if (liveMask != null) {
                    if (!serviceCanManageMembers(context, channel)) {
                        continue;
                    }
                    context.setChannelModes(channel.name(), "-b", List.of(liveMask));
                }
                store.removeChannelBan(expired.channel(), expired.ban().mask());
            } finally {
                processingExpiredBans.remove(processingKey);
            }
        }
    }

    private void enforceKnownOnly(ServiceContext context, P10User user, P10Channel channel) {
        if (user.numeric().equals(context.serviceNumeric())) {
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        enforceKnownOnly(context, user, channel, registration);
    }

    private void enforceKnownOnly(ServiceContext context, P10User user, P10Channel channel,
            ChanServStore.RegisteredChannel registration) {
        if (user.numeric().equals(context.serviceNumeric())) {
            return;
        }
        P10Channel current = context.networkState().channel(channel.name()).orElse(null);
        if (registration == null || current == null
                || (registration.flags() & CHAN_FLAG_KNOWNONLY) == 0
                || !current.memberNumerics().contains(user.numeric())
                || !serviceCanManageMembers(context, current)) {
            return;
        }
        String account = authenticatedUsers.get(user.numeric());
        long accessFlags = account == null ? 0 : store.accessFlags(channel.name(), account);
        if ((accessFlags & FLAG_KNOWN) == 0
                && (account == null || accessLevel(registration, account) == 0)) {
            context.kickUser(channel.name(), user.numeric(), "You must be known to join this channel.");
        }
    }

    private void applyVoiceAll(ServiceContext context, P10User user, P10Channel channel) {
        if (user.numeric().equals(context.serviceNumeric())) {
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        applyVoiceAll(context, user, channel, registration);
    }

    private void applyVoiceAll(ServiceContext context, P10User user, P10Channel channel,
            ChanServStore.RegisteredChannel registration) {
        if (user.numeric().equals(context.serviceNumeric())) {
            return;
        }
        P10Channel current = context.networkState().channel(channel.name()).orElse(null);
        if (registration == null || current == null
                || (registration.flags() & CHAN_FLAG_VOICEALL) == 0
                || !current.memberNumerics().contains(user.numeric())
                || !serviceCanManageMembers(context, current)) {
            return;
        }
        String account = authenticatedUsers.get(user.numeric());
        long accessFlags = account == null ? 0 : store.accessFlags(channel.name(), account);
        if ((accessFlags & FLAG_QUIET) == 0
                && !current.memberModes().getOrDefault(user.numeric(), Set.of()).contains('v')) {
            context.setChannelMemberMode(channel.name(), user.numeric(), 'v', true);
        }
    }

    private void enforceChannelTopic(ServiceContext context, P10Event.ChannelTopicChanged changed) {
        ChanServStore.RegisteredChannel registration = store.channel(changed.channel().name()).orElse(null);
        if (registration == null || (registration.flags() & CHAN_FLAG_SUSPENDED) != 0) {
            return;
        }
        String currentTopic = changed.channel().topic();
        if (!changed.sourceNumeric().equals(context.serviceNumeric())
                && (registration.flags() & CHAN_FLAG_FORCETOPIC) != 0) {
            String savedTopic = store.channelSetting(registration.name(), "topic").orElse(currentTopic);
            if (!savedTopic.equals(currentTopic)) {
                context.setChannelTopic(registration.name(), savedTopic);
            }
            return;
        }
        if ((registration.flags() & CHAN_FLAG_TOPICSAVE) != 0) {
            store.setChannelSetting(registration.name(), "topic", currentTopic);
        }
    }

    private static void addLiveBan(ServiceContext context, P10Channel channel, String mask) {
        boolean alreadySet = channel.modeParameters().getOrDefault('b', List.of()).stream()
                .anyMatch(existing -> existing.equalsIgnoreCase(mask));
        if (!alreadySet) {
            context.setChannelModes(channel.name(), "+b", List.of(mask));
        }
    }

    private static boolean serviceCanManageMembers(ServiceContext context, P10Channel channel) {
        return channel.memberNumerics().contains(context.serviceNumeric())
                && hasOperatorStatus(channel.memberModes().getOrDefault(context.serviceNumeric(), Set.of()));
    }

    private static boolean isService(ServiceContext context, P10User user) {
        return user.numeric().equals(context.serviceNumeric())
                || !context.serverNumeric().isEmpty() && user.serverNumeric().equals(context.serverNumeric())
                || user.modes().contains('k')
                || context.networkState().serverByNumeric(user.serverNumeric())
                        .map(server -> server.modes().contains('s'))
                        .orElse(false);
    }

    private static String userMask(P10User user) {
        return user.nick() + "!" + user.ident() + "@" + user.host();
    }

    private static boolean validBanMask(String mask) {
        if (mask == null || mask.length() > 255) {
            return false;
        }
        int bang = mask.indexOf('!');
        int at = mask.indexOf('@');
        return bang > 0 && at > bang + 1 && at < mask.length() - 1
                && mask.indexOf('!', bang + 1) < 0 && mask.indexOf('@', at + 1) < 0
                && mask.chars().noneMatch(character -> Character.isWhitespace(character)
                        || Character.isISOControl(character) || character == ':' || character == ',');
    }

    private static long parseBanDuration(String value) {
        if (value.isEmpty() || value.length() > 32) {
            return -1;
        }
        long total = 0;
        long amount = 0;
        boolean hasAmount = false;
        for (char character : value.toCharArray()) {
            if (character >= '0' && character <= '9') {
                hasAmount = true;
                try {
                    amount = Math.addExact(Math.multiplyExact(amount, 10), character - '0');
                } catch (ArithmeticException ex) {
                    return -1;
                }
                continue;
            }
            if (!hasAmount) {
                return -1;
            }
            long multiplier = switch (character) {
                case 'm' -> 60;
                case 'h' -> 60 * 60;
                case 'd' -> 24 * 60 * 60;
                case 'w' -> 7 * 24 * 60 * 60;
                case 'M' -> 30L * 24 * 60 * 60;
                case 'y' -> 365L * 24 * 60 * 60;
                default -> -1;
            };
            if (multiplier < 0) {
                return -1;
            }
            try {
                total = Math.addExact(total, Math.multiplyExact(amount, multiplier));
            } catch (ArithmeticException ex) {
                return -1;
            }
            amount = 0;
            hasAmount = false;
        }
        return hasAmount || total < 1 || total > 400_000_000L ? -1 : total;
    }

    private static boolean matchesBan(String mask, P10User user) {
        String regex = Pattern.quote(mask)
                .replace("*", "\\E.*\\Q")
                .replace("?", "\\E.\\Q");
        return Pattern.compile("^" + regex + "$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                .matcher(userMask(user)).matches();
    }

    private void channelUsers(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: USERS <#channel>");
            return;
        }
        P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
        if (channel == null || !channel.memberNumerics().contains(numeric)) {
            reply(context, numeric, "You must be on " + parts[1] + " to list its users.");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        reply(context, numeric, "Users on " + channel.name() + ":");
        int shown = 0;
        for (String member : channel.memberNumerics()) {
            P10User user = context.networkState().userByNumeric(member).orElse(null);
            if (user == null) {
                continue;
            }
            String account = authenticatedUsers.get(member);
            int level = account == null || registration == null ? 0 : accessLevel(registration, account);
            Set<Character> modes = channel.memberModes().getOrDefault(member, Set.of());
            reply(context, numeric, memberPrefix(modes) + clean(user.nick())
                    + (level == 0 ? "" : " (" + accessName(level) + ")"));
            if (++shown == 50) {
                reply(context, numeric, "Additional users omitted.");
                break;
            }
        }
    }

    private void setTopic(ServiceContext context, String numeric, String command, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])
                || command.equals("SETTOPIC") && parts.length < 3) {
            reply(context, numeric, "Usage: " + command + " <#channel>" + (command.equals("SETTOPIC") ? " <topic>" : ""));
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to use " + command + ".");
            return;
        }
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        if (channel == null || !serviceCanManageMembers(context, channel)) {
            reply(context, numeric, "ChanServ must be opped on " + registration.name() + " to change its topic.");
            return;
        }
        String topic = command.equals("CLEARTOPIC") ? "" : joinParts(parts, 2);
        if (!P10Link.validTopic(topic)) {
            reply(context, numeric, "Topic must be at most 300 characters and contain no control characters"
                    + " other than IRC formatting codes.");
            return;
        }
        store.setChannelSetting(registration.name(), "topic", topic);
        context.setChannelTopic(registration.name(), topic);
        reply(context, numeric, topic.isEmpty() ? "The topic has been cleared."
                : "The topic on " + registration.name() + " has been updated.");
    }

    private void channelText(ServiceContext context, String numeric, String command, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: " + command + " <#channel> [<text>]");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        int level = username == null ? 0 : accessLevel(registration, username);
        String setting = command.equals("WELCOME") ? "welcome" : "comment";
        if (parts.length < 3) {
            if (level < ACCESS_OP) {
                reply(context, numeric, "You need op access to view the " + setting + ".");
                return;
            }
            String value = store.channelSetting(registration.name(), setting).orElse("");
            reply(context, numeric, registration.name() + " " + setting + ": "
                    + (value.isEmpty() ? "(none)" : clean(value)));
            return;
        }
        if (level < ACCESS_MASTER) {
            reply(context, numeric, "You need master access to change the " + setting + ".");
            return;
        }
        String value = joinParts(parts, 2);
        if (value.length() > 300 || value.chars().anyMatch(Character::isISOControl)) {
            reply(context, numeric, "Text must be at most 300 characters and contain no control characters.");
            return;
        }
        if ("none".equalsIgnoreCase(value)) {
            value = "";
        }
        store.setChannelSetting(registration.name(), setting, value);
        reply(context, numeric, "The " + setting + " for " + registration.name() + " has been updated.");
    }

    private void announceWelcome(ServiceContext context, P10User user, P10Channel channel) {
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        if (user.numeric().equals(context.serviceNumeric())
                || registration == null
                || (registration.flags() & (CHAN_FLAG_WELCOME | CHAN_FLAG_SUSPENDED)) != CHAN_FLAG_WELCOME) {
            return;
        }
        String account = authenticatedUsers.get(user.numeric());
        long flags = account == null ? 0 : store.accessFlags(channel.name(), account);
        if ((flags & (FLAG_BANNED | FLAG_HIDEWELCOME)) != 0) {
            return;
        }
        String welcome = store.channelSetting(channel.name(), "welcome").orElse("");
        if (!welcome.isBlank()) {
            context.sendChannelMessage(channel.name(), clean(user.nick()) + ": " + clean(welcome));
        }
    }

    private void rejoin(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: REJOIN <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(parts[1]).orElse(null);
        if (registration == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        if ((registration.flags() & CHAN_FLAG_SUSPENDED) != 0) {
            reply(context, numeric, registration.name() + " is suspended.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || accessLevel(registration, username) < ACCESS_OP) {
            reply(context, numeric, "You need op access to make ChanServ rejoin the channel.");
            return;
        }
        P10Channel channel = context.networkState().channel(registration.name()).orElse(null);
        if (channel != null && channel.memberNumerics().contains(context.serviceNumeric())) {
            reply(context, numeric, "ChanServ is already on " + registration.name() + ".");
            return;
        }
        context.joinChannel(registration.name());
        reply(context, numeric, "ChanServ is rejoining " + registration.name() + ".");
    }

    private void dropChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, numeric, "Usage: DROP <#channel>");
            return;
        }
        ChanServStore.RegisteredChannel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, numeric, parts[1] + " is not registered.");
            return;
        }
        String username = authenticatedUsers.get(numeric);
        if (username == null || !username.equalsIgnoreCase(channel.founder())) {
            reply(context, numeric, "Only the founder can drop a registered channel.");
            return;
        }
        if (store.removeChannel(channel.name())) {
            context.networkState().channel(channel.name()).ifPresent(current -> {
                if (current.memberNumerics().contains(context.serviceNumeric())) {
                    context.partChannel(current.name(), "Channel registration removed.");
                }
            });
            reply(context, numeric, channel.name() + " is no longer registered.");
        } else {
            reply(context, numeric, "The channel registration could not be removed.");
        }
    }

    private void applyStoredAccess(ServiceContext context, P10User user, P10Channel channel) {
        if (isService(context, user)) {
            return;
        }
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        applyStoredAccess(context, user, channel, registration);
    }

    private void applyStoredAccess(ServiceContext context, P10User user, P10Channel channel,
            ChanServStore.RegisteredChannel registration) {
        if (isService(context, user)) {
            return;
        }
        String username = authenticatedUsers.get(user.numeric());
        if (registration == null) {
            return;
        }
        int level = username == null ? 0 : accessLevel(registration, username);
        long flags = username == null ? 0 : store.accessFlags(channel.name(), username);
        if ((flags & FLAG_BANNED) != 0 && serviceCanManageMembers(context, channel)) {
            context.kickUser(channel.name(), user.numeric(), "You are banned from this channel.");
            return;
        }
        Set<Character> modes = channel.memberModes().getOrDefault(user.numeric(), Set.of());
        char wanted = statusMode(level);
        if (((flags & FLAG_DENY) != 0 && strength(wanted) >= strength('o'))
                || ((flags & FLAG_QUIET) != 0 && wanted == 'v')) {
            wanted = 0;
        }
        int allowedStrength = strength(wanted);
        Set<Character> remaining = new java.util.HashSet<>(modes);
        for (char mode : "qaohv".toCharArray()) {
            if (modes.contains(mode) && strength(mode) > allowedStrength) {
                context.setChannelMemberMode(channel.name(), user.numeric(), mode, false);
                remaining.remove(mode);
            }
        }
        if (wanted != 0 && strength(wanted) > strongest(remaining)) {
            context.setChannelMemberMode(channel.name(), user.numeric(), wanted, true);
        }
        if (extendedModes) {
            if ((flags & FLAG_AUTOHALFOP) != 0 && (flags & FLAG_HALFOP) != 0
                    && wanted != 'h' && !modes.contains('h')) {
                context.setChannelMemberMode(channel.name(), user.numeric(), 'h', true);
            }
            if ((flags & FLAG_AUTOADMIN) != 0 && (flags & FLAG_MASTER) != 0
                    && wanted != 'a' && !modes.contains('a')) {
                context.setChannelMemberMode(channel.name(), user.numeric(), 'a', true);
            }
            if ((flags & FLAG_AUTOOWNER) != 0 && (flags & FLAG_OWNER) != 0
                    && wanted != 'q' && !modes.contains('q')) {
                context.setChannelMemberMode(channel.name(), user.numeric(), 'q', true);
            }
        }
    }

    private void joinAndEnforce(ServiceContext context, P10Channel channel) {
        if (isChannelSuspended(channel.name())) {
            return;
        }
        if (context.serviceNumeric().isEmpty()
                || !channel.memberNumerics().contains(context.serviceNumeric())) {
            context.joinChannel(channel.name());
            return;
        }
        enforceChannelModes(context, channel);
    }

    private void enforceChannelModes(ServiceContext context, P10Channel channel) {
        if (isChannelSuspended(channel.name())) {
            return;
        }
        if (context.serviceNumeric().isEmpty()
                || !channel.memberNumerics().contains(context.serviceNumeric())) {
            return;
        }
        channel = context.networkState().channel(channel.name()).orElse(channel);
        ChanServStore.ChannelModePolicy policy = store.channelModePolicy(channel.name()).orElse(null);
        if (policy == null) {
            return;
        }
        boolean autoLimitEnabled = store.channel(channel.name())
                .filter(registration -> (registration.flags() & CHAN_FLAG_AUTOLIMIT) != 0)
                .isPresent();
        StringBuilder modeChange = new StringBuilder();
        List<String> arguments = new ArrayList<>();
        for (char mode : CHANNEL_MODE_ORDER.toCharArray()) {
            if (mode == 'l' && autoLimitEnabled) {
                continue;
            }
            if (policy.deniedModes().indexOf(mode) >= 0 && channel.modes().contains(mode)) {
                appendMode(modeChange, '-', mode);
                if (mode == 'k') {
                    arguments.add(requiredModeParameter(channel, mode));
                }
            }
        }
        for (char mode : CHANNEL_MODE_ORDER.toCharArray()) {
            if (mode == 'l' && autoLimitEnabled) {
                continue;
            }
            if (policy.forcedModes().indexOf(mode) < 0) {
                continue;
            }
            if (mode == 'k') {
                String currentKey = channel.modeParameters().getOrDefault(mode, List.of()).stream()
                        .findFirst().orElse("");
                if (!currentKey.equals(policy.key())) {
                    appendMode(modeChange, '+', mode);
                    arguments.add(policy.key());
                }
            } else if (mode == 'l') {
                String currentLimit = channel.modeParameters().getOrDefault(mode, List.of()).stream()
                        .findFirst().orElse("");
                if (!currentLimit.equals(String.valueOf(policy.limit()))) {
                    appendMode(modeChange, '+', mode);
                    arguments.add(String.valueOf(policy.limit()));
                }
            } else if (!channel.modes().contains(mode)) {
                appendMode(modeChange, '+', mode);
            }
        }
        if (!modeChange.isEmpty()) {
            context.setChannelModes(channel.name(), modeChange.toString(), arguments);
        }
    }

    private void setStandardChannelModes(ServiceContext context, P10Channel channel) {
        channel = context.networkState().channel(channel.name()).orElse(channel);
        StringBuilder missingModes = new StringBuilder("+");
        for (char mode : STANDARD_CHANNEL_MODES.toCharArray()) {
            if (!channel.modes().contains(mode)) {
                missingModes.append(mode);
            }
        }
        if (missingModes.length() > 1) {
            context.setChannelModes(channel.name(), missingModes.toString(), List.of());
        }
    }

    private void removeRegisteredOnlyMode(ServiceContext context, String numeric, P10Channel channel) {
        if (numeric.equals(context.serviceNumeric()) && channel.modes().contains('R')) {
            context.setChannelModes(channel.name(), "-R", List.of());
        }
    }

    private void updateAutoLimit(ServiceContext context, P10Channel channel) {
        updateAutoLimit(context, channel, false);
    }

    private void updateAutoLimit(ServiceContext context, P10Channel channel, boolean force) {
        ChanServStore.RegisteredChannel registration = store.channel(channel.name()).orElse(null);
        updateAutoLimit(context, channel, force, registration);
    }

    private void updateAutoLimit(ServiceContext context, P10Channel channel, boolean force,
            ChanServStore.RegisteredChannel registration) {
        P10Channel current = context.networkState().channel(channel.name()).orElse(channel);
        if (registration == null || (registration.flags() & CHAN_FLAG_AUTOLIMIT) == 0
                || (registration.flags() & CHAN_FLAG_SUSPENDED) != 0
                || !serviceCanManageMembers(context, current)) {
            return;
        }

        int threshold = store.channelAutoLimit(registration.name());
        int userCount = current.memberNumerics().size();
        List<String> limitParameters = current.modeParameters().getOrDefault('l', List.of());
        int currentLimit = 0;
        if (!limitParameters.isEmpty()) {
            try {
                currentLimit = Integer.parseInt(limitParameters.get(0));
            } catch (NumberFormatException ignored) {
                currentLimit = 0;
            }
        }
        boolean shouldUpdate = force || currentLimit < 1
                || userCount >= currentLimit - threshold / 2
                || userCount <= currentLimit - (3 * threshold) / 2;
        if (shouldUpdate) {
            context.setChannelModes(current.name(), "+l", List.of(String.valueOf(userCount + threshold)));
        }
    }

    private boolean isChannelSuspended(String channel) {
        return store.channel(channel)
                .filter(registration -> (registration.flags() & CHAN_FLAG_SUSPENDED) != 0)
                .isPresent();
    }

    private static String requiredModeParameter(P10Channel channel, char mode) {
        return channel.modeParameters().getOrDefault(mode, List.of()).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Channel " + channel.name() + " has mode " + mode + " without its parameter"));
    }

    private static void appendMode(StringBuilder modeChange, char sign, char mode) {
        int lastPlus = modeChange.lastIndexOf("+");
        int lastMinus = modeChange.lastIndexOf("-");
        int lastSignIndex = Math.max(lastPlus, lastMinus);
        if (lastSignIndex < 0 || modeChange.charAt(lastSignIndex) != sign) {
            modeChange.append(sign);
        }
        modeChange.append(mode);
    }

    private static ParsedModePolicy parseModePolicy(String modeText, List<String> arguments) {
        if ("none".equalsIgnoreCase(modeText)) {
            if (!arguments.isEmpty()) {
                throw new IllegalArgumentException("CHANMODE none does not accept mode arguments.");
            }
            return new ParsedModePolicy("", "", "", null);
        }
        if (modeText.isEmpty()) {
            throw new IllegalArgumentException("Specify channel modes or use none.");
        }

        Set<Character> forced = new LinkedHashSet<>();
        Set<Character> denied = new LinkedHashSet<>();
        Set<Character> seen = new LinkedHashSet<>();
        String key = "";
        Integer limit = null;
        boolean adding = true;
        boolean sawSign = false;
        int argumentIndex = 0;
        for (char mode : modeText.toCharArray()) {
            if (mode == '+') {
                adding = true;
                sawSign = true;
                continue;
            }
            if (mode == '-') {
                adding = false;
                sawSign = true;
                continue;
            }
            if (!sawSign || CHANNEL_MODE_ORDER.indexOf(mode) < 0 || !seen.add(mode)) {
                throw new IllegalArgumentException("Invalid or repeated channel mode: " + mode + ".");
            }
            (adding ? forced : denied).add(mode);
            if (adding && (mode == 'k' || mode == 'l')) {
                if (argumentIndex >= arguments.size()) {
                    throw new IllegalArgumentException("A value is required for +" + mode + ".");
                }
                String argument = arguments.get(argumentIndex++);
                if (mode == 'k') {
                    if (argument.length() > 23 || argument.chars().anyMatch(character ->
                            Character.isWhitespace(character) || Character.isISOControl(character)
                                    || character == ':')) {
                        throw new IllegalArgumentException("The channel key must be at most 23 characters.");
                    }
                    key = argument;
                } else {
                    try {
                        limit = Integer.valueOf(argument);
                    } catch (NumberFormatException ex) {
                        throw new IllegalArgumentException("The channel limit must be a positive number.", ex);
                    }
                    if (limit < 1 || limit >= 65535) {
                        throw new IllegalArgumentException("The channel limit must be between 1 and 65534.");
                    }
                }
            }
        }
        if (forced.contains('s')) {
            forced.remove('p');
            denied.add('p');
        } else if (forced.contains('p')) {
            forced.remove('s');
            denied.add('s');
        }
        if (!arguments.isEmpty() && argumentIndex != arguments.size()) {
            throw new IllegalArgumentException("Unexpected channel mode argument.");
        }

        return new ParsedModePolicy(
                orderedModes(forced), orderedModes(denied), key, limit);
    }

    private static String orderedModes(Set<Character> modes) {
        StringBuilder result = new StringBuilder();
        for (char mode : CHANNEL_MODE_ORDER.toCharArray()) {
            if (modes.contains(mode)) {
                result.append(mode);
            }
        }
        return result.toString();
    }

    private static String formatModePolicy(ChanServStore.ChannelModePolicy policy) {
        if (policy == null || policy.forcedModes().isEmpty() && policy.deniedModes().isEmpty()) {
            return "(none)";
        }
        StringBuilder result = new StringBuilder();
        if (!policy.forcedModes().isEmpty()) {
            result.append('+').append(policy.forcedModes());
        }
        if (!policy.deniedModes().isEmpty()) {
            result.append('-').append(policy.deniedModes());
        }
        if (policy.forcedModes().indexOf('l') >= 0) {
            result.append(' ').append(policy.limit());
        }
        if (policy.forcedModes().indexOf('k') >= 0) {
            result.append(' ').append(policy.key());
        }
        return result.toString();
    }

    private void applyChangedAccess(ServiceContext context, String numeric, String channelName, int oldLevel, int level) {
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (user != null && isService(context, user)) {
            return;
        }
        P10Channel channel = context.networkState().channel(channelName).orElse(null);
        if (channel == null) {
            return;
        }
        Set<Character> modes = channel.memberModes().getOrDefault(numeric, Set.of());
        char oldMode = statusMode(oldLevel);
        char newMode = statusMode(level);
        Set<Character> remaining = new java.util.HashSet<>(modes);
        if (oldMode != 0 && oldMode != newMode && modes.contains(oldMode)
                && strength(oldMode) > strength(newMode)) {
            context.setChannelMemberMode(channelName, numeric, oldMode, false);
            remaining.remove(oldMode);
        }
        if (newMode != 0 && strength(newMode) > strongest(remaining)) {
            context.setChannelMemberMode(channelName, numeric, newMode, true);
        }
    }

    /** Channel status mode granted by an access rank, or 0 for none. */
    private char statusMode(int level) {
        if (level >= ACCESS_FOUNDER) {
            return extendedModes ? 'q' : 'o';
        }
        if (level >= ACCESS_MASTER) {
            return extendedModes ? 'a' : 'o';
        }
        if (level >= ACCESS_OP) {
            return 'o';
        }
        if (level >= ACCESS_HALFOP) {
            return extendedModes ? 'h' : 'v';
        }
        return level >= ACCESS_VOICE ? 'v' : 0;
    }

    private static int strength(char mode) {
        return switch (mode) {
            case 'y' -> 6;
            case 'q' -> 5;
            case 'a' -> 4;
            case 'o' -> 3;
            case 'h' -> 2;
            case 'v' -> 1;
            default -> 0;
        };
    }

    private static int strongest(Set<Character> modes) {
        int best = 0;
        for (char mode : modes) {
            best = Math.max(best, strength(mode));
        }
        return best;
    }

    /** Converts the stored legacy values (1 voice, 2 op, 3 master, 4 founder, 5 halfop) to ranks. */
    private static int rank(int stored) {
        return switch (stored) {
            case 5 -> ACCESS_HALFOP;
            case 2 -> ACCESS_OP;
            case 3 -> ACCESS_MASTER;
            case 4 -> ACCESS_FOUNDER;
            default -> stored;
        };
    }

    private static int storedLevel(int rank) {
        return switch (rank) {
            case ACCESS_HALFOP -> 5;
            case ACCESS_OP -> 2;
            case ACCESS_MASTER -> 3;
            case ACCESS_FOUNDER -> 4;
            default -> rank;
        };
    }

    private int accessLevel(ChanServStore.RegisteredChannel channel, String username) {
        if (channel.founder().equalsIgnoreCase(username)) {
            return ACCESS_FOUNDER;
        }
        int storedRank = rank(store.accessLevel(channel.name(), username));
        int flagsRank = accessLevelFromFlags(store.accessFlags(channel.name(), username), channel, username);
        return Math.max(storedRank, flagsRank);
    }

    private static boolean hasOperatorStatus(Set<Character> modes) {
        return modes.contains('q') || modes.contains('a') || modes.contains('o') || modes.contains('y');
    }

    private static String memberPrefix(Set<Character> modes) {
        if (modes.contains('q')) {
            return "~";
        }
        if (modes.contains('a')) {
            return "&";
        }
        if (modes.contains('o') || modes.contains('y')) {
            return "@";
        }
        if (modes.contains('h')) {
            return "%";
        }
        return modes.contains('v') ? "+" : "";
    }

    private static int parseAccessLevel(String level) {
        return switch (level.toLowerCase(Locale.ROOT)) {
            case "none" -> 0;
            case "voice" -> ACCESS_VOICE;
            case "halfop" -> ACCESS_HALFOP;
            case "op" -> ACCESS_OP;
            case "master" -> ACCESS_MASTER;
            case "owner" -> ACCESS_OWNER;
            default -> -1;
        };
    }

    private static String accessName(int level) {
        return switch (level) {
            case ACCESS_VOICE -> "voice";
            case ACCESS_HALFOP -> "halfop";
            case ACCESS_OP -> "op";
            case ACCESS_MASTER -> "master";
            case ACCESS_FOUNDER -> "founder";
            case ACCESS_OWNER -> "owner";
            default -> "none";
        };
    }

    private static boolean validAccount(String account) {
        return account != null && account.matches("[A-Za-z0-9-]{1,32}");
    }

    private static boolean validChannel(String channel) {
        return channel != null && channel.startsWith("#") && channel.length() > 1
                && channel.chars().noneMatch(character -> Character.isWhitespace(character)
                        || Character.isISOControl(character) || character == ',' || character == ':');
    }

    private static boolean validEmail(String email) {
        return email.length() <= 320 && email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")
                && email.chars().noneMatch(Character::isISOControl);
    }

    private static boolean validPassword(String password) {
        return password.length() >= 8 && password.length() <= 128
                && password.chars().anyMatch(Character::isLetter)
                && password.chars().anyMatch(Character::isDigit)
                && password.chars().noneMatch(Character::isISOControl);
    }

    private static String randomPassword() {
        StringBuilder password = new StringBuilder(16);
        for (int i = 0; i < 16; i++) {
            password.append(PASSWORD_ALPHABET.charAt(RANDOM.nextInt(PASSWORD_ALPHABET.length())));
        }
        return password.toString();
    }

    private static String clean(String value) {
        return value.replaceAll("\\p{Cntrl}", " ");
    }

    private static String joinParts(String[] parts, int start) {
        return String.join(" ", java.util.Arrays.copyOfRange(parts, start, parts.length));
    }

    private void reply(ServiceContext context, String numeric, String message) {
        String account = authenticatedUsers.get(numeric);
        if (account != null && (store.accountFlags(account) & USER_FLAG_NOTICE) != 0) {
            context.notice(numeric, message);
        } else {
            context.reply(numeric, message);
        }
    }
}
