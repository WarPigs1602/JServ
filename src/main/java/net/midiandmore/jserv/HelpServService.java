package net.midiandmore.jserv;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

final class HelpServService implements P10Service {
    private static final int MAX_RESULTS = 10;
    private enum Level {
        IMPROPER,
        USER,
        PEON,
        FRIEND,
        TRIAL,
        STAFF,
        OPER,
        ADMIN
    }

    private static String temporaryBanKey(P10User user) {
        return user.accountName().isBlank() ? "numeric:" + user.numeric() : "account:" + key(user.accountName());
    }

    private record HelpCommand(ServiceCommandHelp.Command details, Level requiredLevel) {
    }

    private static final List<HelpCommand> COMMANDS = List.of(
            command("HELP", "HELP [selection|alias|topic|command]", "Browse help topics or command details.", Level.USER),
            command("SEARCH", "SEARCH <text>", "Search help topic names and contents.", Level.USER),
            command("SHOWCOMMANDS", "SHOWCOMMANDS [level]", "List commands available at your HelpServ level.", Level.USER),
            command("COMMAND", "COMMAND <name>", "Show syntax and details for a command.", Level.USER),
            command("ALIASES", "ALIASES", "List aliases in the configured help menu.", Level.STAFF),
            command("WHOAMI", "WHOAMI", "Show your HelpServ account and support status.", Level.USER),
            command("WHOIS", "WHOIS <nick ...>", "Show HelpServ account details for online users.", Level.STAFF),
            command("CHANNEL", "CHANNEL <#channel>", "List members of a configured support channel.", Level.TRIAL),
            command("STATUS", "STATUS", "Show HelpServ runtime and configuration status.", Level.OPER),
            command("VERSION", "VERSION", "Show the HelpServ version.", Level.USER),
            command("ADDCHAN", "ADDCHAN <#channel>", "Add a channel to HelpServ management.", Level.ADMIN),
            command("DELCHAN", "DELCHAN <#channel>", "Remove a channel from HelpServ management.", Level.ADMIN),
            command("LISTCHAN", "LISTCHAN", "List HelpServ-managed channels.", Level.STAFF),
            command("ENQUEUE", "ENQUEUE <#channel>", "Join an active support queue.", Level.USER),
            command("DEQUEUE", "DEQUEUE <#channel>", "Leave a support queue.", Level.USER),
            command("QUEUE", "QUEUE <#channel> [summary|list|on|off|next|done|maintain|reset]",
                    "View and manage a support queue.", Level.USER),
            command("QUEUESTATUS", "QUEUESTATUS <#channel>", "Show the support queue.", Level.USER),
            command("NEXT", "NEXT <#channel> [count]", "Serve the next queued users.", Level.TRIAL),
            command("DONE", "DONE <#channel> <nick>", "Finish helping a queued user.", Level.TRIAL),
            command("QUEUEON", "QUEUEON <#channel>", "Enable a support queue.", Level.STAFF),
            command("QUEUEOFF", "QUEUEOFF <#channel>", "Disable a support queue.", Level.STAFF),
            command("AUTOQUEUE", "AUTOQUEUE <#channel> [amount]", "Maintain a number of active support requests.", Level.TRIAL),
            command("CHANCONF", "CHANCONF <#channel> [QUEUE|TICKET ON|OFF]", "View or update channel settings.", Level.STAFF),
            command("WELCOME", "WELCOME <#channel> [message|CLEAR]", "View or update a channel welcome.", Level.STAFF),
            command("TOPIC", "TOPIC <#channel> [SET <text>|CLEAR]", "View or update a channel topic.", Level.STAFF),
            command("TICKET", "TICKET <#channel> <nick> [duration] [message]", "Issue an invite ticket.", Level.TRIAL),
            command("TICKETS", "TICKETS <#channel>", "List valid invite tickets.", Level.STAFF),
            command("SHOWTICKET", "SHOWTICKET <#channel> <account>", "Show an account's ticket.", Level.STAFF),
            command("RESOLVE", "RESOLVE <#channel> <account>", "Revoke an invite ticket.", Level.STAFF),
            command("TICKETMSG", "TICKETMSG <#channel> [message|CLEAR]", "View or update ticket information.", Level.STAFF),
            command("TERM", "TERM <#channel|GLOBAL> [LIST|LISTFULL|FIND|ADD|DEL|GET]",
                    "Manage or search response terms.", Level.STAFF),
            command("?", "? [#channel] <term>", "Find a support term.", Level.USER),
            command("?+", "?+ <#channel> <term> [nick ...]", "Find a term, remove named users from the queue, and advance it.", Level.TRIAL),
            command("?-", "?- <#channel> <term> [nick ...]", "Find a term and remove named users from the queue.", Level.TRIAL),
            command("TERMSTATS", "TERMSTATS <#channel|GLOBAL>", "Show response-term usage statistics.", Level.OPER),
            command("CENSOR", "CENSOR <#channel> [LIST|ADD [WARN|KICK|CHANBAN] <pattern> [reason]|DEL <pattern|#index>]",
                    "Manage channel message censor rules.", Level.STAFF),
            command("CHANBAN", "CHANBAN <#channel> [LIST|ADD|DEL <mask> ...]", "Manage channel bans.", Level.TRIAL),
            command("STATS", "STATS <#channel> [account] [days]", "Show staff activity for a channel.", Level.STAFF),
            command("RATING", "RATING <#channel> [days]", "Show your recent support activity.", Level.TRIAL),
            command("CHANSTATS", "CHANSTATS <#channel> [days]", "Show channel activity statistics.", Level.STAFF),
            command("TOP10", "TOP10 <#channel> [days]", "Rank staff by message activity.", Level.STAFF),
            command("ACTIVESTAFF", "ACTIVESTAFF <#channel>", "List active staff in a support channel.", Level.ADMIN),
            command("REPORT", "REPORT <#source> [#destination|OFF]", "Configure periodic channel activity reports.", Level.OPER),
            command("IDLEKICK", "IDLEKICK <#channel> [duration|OFF]", "Configure idle removal for regular users.", Level.OPER),
            command("KICK", "KICK <#channel> <nick> [reason]", "Kick a user from a support channel.", Level.TRIAL),
            command("EVERYONEOUT", "EVERYONEOUT <#channel> [ALL|UNAUTHED] [reason]",
                    "Remove regular users from a support channel and set it invite-only.", Level.STAFF),
            command("DNMO", "DNMO <#channel> <nick>", "Move a queued user to the end of the queue.", Level.STAFF),
            command("OP", "OP <#channel> <nick>", "Grant channel operator status.", Level.STAFF),
            command("DEOP", "DEOP <#channel> <nick>", "Remove channel operator status.", Level.STAFF),
            command("VOICE", "VOICE <#channel> <nick>", "Grant channel voice status.", Level.TRIAL),
            command("DEVOICE", "DEVOICE <#channel> <nick>", "Remove channel voice status.", Level.TRIAL),
            command("MESSAGE", "MESSAGE <#channel> <text>", "Send a message to a support channel.", Level.TRIAL),
            command("CHECKCHANNEL", "CHECKCHANNEL <#channel>", "Show channel membership and topic.", Level.STAFF),
            command("INVITE", "INVITE <#channel>", "Invite yourself to a configured support channel.", Level.USER),
            command("TRIAL", "TRIAL <account>", "Grant trial helper access.", Level.OPER),
            command("STAFF", "STAFF <account>", "Grant staff access.", Level.OPER),
            command("OPER", "OPER <account>", "Grant HelpServ operator access.", Level.OPER),
            command("ADMIN", "ADMIN <account>", "Grant HelpServ administrator access.", Level.ADMIN),
            command("FRIEND", "FRIEND <account>", "Grant friend access.", Level.STAFF),
            command("PEON", "PEON <account>", "Set an account to the basic support level.", Level.STAFF),
            command("IMPROPER", "IMPROPER <account>", "Mark an account as improper.", Level.STAFF),
            command("OUT", "OUT <nick> [duration]", "Temporarily revoke a user's HelpServ access.", Level.STAFF),
            command("DELUSER", "DELUSER <account>", "Delete a HelpServ account.", Level.OPER),
            command("LISTUSER", "LISTUSER", "List HelpServ staff accounts.", Level.STAFF));

    private record QueueEntry(String numeric, String nick, long queuedAt) {
    }

    private record CensorRule(String pattern, Pattern compiled, String type, String reason) {
    }

    private record StatsKey(String channel, String day, String account) {
    }

    private record TermKey(String channel, String term) {
    }

    private record ActivityKey(String channel, String numeric) {
    }

    private record HelpTerm(String channel, String name, String description) {
    }

    private static final class ReportWindow {
        private long lines;
        private long words;
        private long joins;
        private long queueUses;
        private long staffLines;

        private void clear() {
            lines = 0;
            words = 0;
            joins = 0;
            queueUses = 0;
            staffLines = 0;
        }
    }

    private static final long DEFAULT_TICKET_LIFETIME = 2 * 24 * 60 * 60;
    private static final long MAX_TICKET_LIFETIME = 60 * 24 * 60 * 60;

    private final Map<String, String> topics;
    private final HelpMenu menu;
    private final Set<String> supportChannels;
    private final Set<String> activeQueues;
    private final Map<String, Level> staffLevels;
    private final HelpServStore store;
    private final ChanServStore chanServStore;
    private final Map<String, Map<String, String>> channelSettings;
    private final Map<String, HelpServStore.Ticket> memoryTickets = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<String, CensorRule>> censorRules = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<String, HelpTerm>> terms = new LinkedHashMap<>();
    private final Map<StatsKey, HelpServStore.DailyStats> memoryStats = new LinkedHashMap<>();
    private final Map<String, HelpMenu.Entry> menuStates = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<String, QueueEntry>> waiting = new LinkedHashMap<>();
    private final Map<String, LinkedHashMap<String, QueueEntry>> beingHelped = new LinkedHashMap<>();
    private final Map<String, Long> nextJoinAttempt = new LinkedHashMap<>();
    private final Map<TermKey, Long> termUsage = new LinkedHashMap<>();
    private final Map<ActivityKey, Long> lastActivity = new LinkedHashMap<>();
    private final Map<String, ReportWindow> reportWindows = new LinkedHashMap<>();
    private final Map<String, Long> temporaryBans = new LinkedHashMap<>();
    private final long startedAt = Instant.now().getEpochSecond();
    private long nextReportAt = (startedAt / 300 + 1) * 300;

    HelpServService(Map<String, String> options) {
        this(null, options);
    }

    HelpServService(Database database, Map<String, String> options) {
        Map<String, String> configuredTopics = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        options.forEach((key, value) -> {
            if (key.startsWith("topic.")) {
                String name = key.substring("topic.".length());
                if (!name.matches("[A-Za-z0-9_-]{1,32}")) {
                    throw new IllegalArgumentException(
                            "HelpServ topic names must be 1-32 letters, digits, '_' or '-'");
                }
                if (!value.isBlank()) {
                    configuredTopics.put(name, value);
                }
            }
        });
        topics = Collections.unmodifiableMap(configuredTopics);
        String helpFile = options.getOrDefault("helpFile", "").trim();
        menu = !helpFile.isEmpty() ? HelpMenu.load(helpFile)
                : options.containsKey("menu") ? HelpMenu.parseText(options.get("menu")) : null;
        Set<String> configuredChannels = channels(options.getOrDefault("supportChannels", ""));
        Set<String> initialQueues = channels(options.getOrDefault(
                "queueChannels", String.join(",", configuredChannels)));
        if (!configuredChannels.containsAll(initialQueues)) {
            throw new IllegalArgumentException("HelpServ queueChannels must be included in supportChannels");
        }
        Map<String, Level> configuredStaff = staffLevels(options);
        store = database == null ? null : new HelpServStore(database);
        chanServStore = database == null ? null : new ChanServStore(database);
        supportChannels = new LinkedHashSet<>();
        if (store != null) {
            store.seedSupportChannels(configuredChannels);
            store.supportChannels().stream()
                    .filter(channel -> !isForbiddenChannel(channel))
                    .forEach(supportChannels::add);
        } else {
            supportChannels.addAll(configuredChannels);
        }
        activeQueues = new LinkedHashSet<>(initialQueues);
        if (store == null) {
            channelSettings = new LinkedHashMap<>();
            terms.put("", new LinkedHashMap<>());
        } else {
            store.seedQueueChannels(supportChannels, initialQueues);
            store.seedChannelCommands(supportChannels);
            channelSettings = new LinkedHashMap<>();
            store.channelSettings().forEach((channel, settings) ->
                    channelSettings.put(channel, new LinkedHashMap<>(settings)));
            activeQueues.clear();
            channelSettings.forEach((channel, settings) -> {
                if (supportChannels.contains(channel) && "on".equals(settings.get("queue"))) {
                    activeQueues.add(channel);
                }
            });
            for (String channel : supportChannels) {
                for (HelpServStore.CensorEntry entry : store.censors(channel)) {
                    censorRules.computeIfAbsent(channel, ignored -> new LinkedHashMap<>())
                            .put(key(entry.pattern()), censorRule(entry.pattern(), entry.type(), entry.reason()));
                }
                loadTerms(channel);
            }
            loadTerms("");
        }
        if (store == null) {
            staffLevels = new LinkedHashMap<>(configuredStaff);
        } else {
            Map<String, String> seeds = new LinkedHashMap<>();
            configuredStaff.forEach((account, level) -> seeds.put(account, level.name()));
            store.seedAccounts(seeds, Instant.now().getEpochSecond());
            staffLevels = new LinkedHashMap<>();
            store.accounts().forEach((account, level) ->
                    staffLevels.put(account, Level.valueOf(level.toUpperCase(Locale.ROOT))));
        }
    }

    @Override
    public synchronized void onMessage(
            ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            showHelp(context, sourceNumeric, "");
            return;
        }
        String[] parts = trimmed.split("\\s+", 3);
        String command = parts[0].toUpperCase(Locale.ROOT);
        P10User user = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        if (user != null && level(user) == Level.IMPROPER) {
            context.reply(sourceNumeric, "HelpServ access is not available to this account.");
            return;
        }
        if (command.matches("\\d+")) {
            selectMenu(context, sourceNumeric, command);
            return;
        }
        switch (command) {
            case "HELP" -> showHelp(context, sourceNumeric, parts.length > 1 ? parts[1] : "");
            case "SEARCH" -> search(context, sourceNumeric, parts);
            case "SHOWCOMMANDS" -> showCommands(context, sourceNumeric, parts);
            case "COMMAND" -> showCommand(context, sourceNumeric, parts.length > 1 ? parts[1] : "");
            case "ALIASES" -> listAliases(context, sourceNumeric);
            case "WHOAMI" -> whoAmI(context, sourceNumeric);
            case "WHOIS" -> whoIs(context, sourceNumeric, parts);
            case "CHANNEL" -> channelMembers(context, sourceNumeric, parts);
            case "STATUS" -> status(context, sourceNumeric);
            case "VERSION" -> context.reply(sourceNumeric, "HelpServ service 1.0-SNAPSHOT (JServ)");
            case "ADDCHAN" -> manageChannel(context, sourceNumeric, parts, true);
            case "DELCHAN" -> manageChannel(context, sourceNumeric, parts, false);
            case "LISTCHAN" -> listManagedChannels(context, sourceNumeric);
            case "ENQUEUE" -> enqueueCommand(context, sourceNumeric, parts);
            case "DEQUEUE" -> dequeueCommand(context, sourceNumeric, parts);
            case "QUEUESTATUS" -> queueStatus(context, sourceNumeric, parts);
            case "QUEUE" -> queueCommand(context, sourceNumeric, parts);
            case "NEXT" -> next(context, sourceNumeric, parts);
            case "DONE" -> done(context, sourceNumeric, parts);
            case "AUTOQUEUE" -> autoQueue(context, sourceNumeric, parts);
            case "QUEUEON" -> setQueue(context, sourceNumeric, parts, true);
            case "QUEUEOFF" -> setQueue(context, sourceNumeric, parts, false);
            case "CHANCONF" -> channelConfig(context, sourceNumeric, parts);
            case "WELCOME" -> welcome(context, sourceNumeric, parts);
            case "TOPIC" -> topic(context, sourceNumeric, parts);
            case "TICKET" -> issueTicket(context, sourceNumeric, parts);
            case "TICKETS" -> listTickets(context, sourceNumeric, parts);
            case "SHOWTICKET" -> showTicket(context, sourceNumeric, parts);
            case "RESOLVE" -> resolveTicket(context, sourceNumeric, parts);
            case "TICKETMSG" -> ticketMessage(context, sourceNumeric, parts);
            case "TERM" -> manageTerms(context, sourceNumeric, parts);
            case "?" -> termLookupCommand(context, sourceNumeric, "?",
                    parts.length > 1 ? parts[1] + (parts.length > 2 ? " " + parts[2] : "") : "");
            case "?+" -> termLookupCommand(context, sourceNumeric, "?+",
                    parts.length > 1 ? parts[1] + (parts.length > 2 ? " " + parts[2] : "") : "");
            case "?-" -> termLookupCommand(context, sourceNumeric, "?-",
                    parts.length > 1 ? parts[1] + (parts.length > 2 ? " " + parts[2] : "") : "");
            case "TERMSTATS" -> termStats(context, sourceNumeric, parts);
            case "CENSOR" -> censor(context, sourceNumeric, parts);
            case "STATS" -> staffStats(context, sourceNumeric, parts);
            case "CHANSTATS" -> channelStats(context, sourceNumeric, parts);
            case "TOP10" -> topStaff(context, sourceNumeric, parts);
            case "RATING" -> rating(context, sourceNumeric, parts);
            case "ACTIVESTAFF" -> activeStaff(context, sourceNumeric, parts);
            case "REPORT" -> report(context, sourceNumeric, parts);
            case "IDLEKICK" -> idleKick(context, sourceNumeric, parts);
            case "KICK" -> kick(context, sourceNumeric, parts);
            case "CHANBAN" -> channelBan(context, sourceNumeric, parts);
            case "EVERYONEOUT" -> everyoneOut(context, sourceNumeric, parts);
            case "DNMO" -> dnmo(context, sourceNumeric, parts);
            case "OP", "DEOP", "VOICE", "DEVOICE" -> memberMode(context, sourceNumeric, command, parts);
            case "MESSAGE" -> channelMessage(context, sourceNumeric, parts);
            case "CHECKCHANNEL" -> checkChannel(context, sourceNumeric, parts);
            case "INVITE" -> invite(context, sourceNumeric, parts);
            case "TRIAL", "STAFF", "OPER", "ADMIN", "FRIEND", "PEON", "IMPROPER" ->
                    setStaffLevel(context, sourceNumeric, command, parts);
            case "DELUSER" -> deleteStaffAccount(context, sourceNumeric, parts);
            case "LISTUSER" -> listStaffAccounts(context, sourceNumeric);
            case "OUT" -> out(context, sourceNumeric, parts);
            default -> {
                if (menu != null && menu.alias(command) != null) {
                    showEntry(context, sourceNumeric, menu.alias(command));
                } else {
                    context.reply(sourceNumeric, "Unknown command. Try HELP.");
                }
            }
        }
    }

    private void manageTerms(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: TERM <#channel|GLOBAL> [LIST [pattern]|LISTFULL|FIND <pattern>|ADD <name> <description>|DEL <name ...>|GET <name>]");
            return;
        }
        String scope = parts[1].equalsIgnoreCase("GLOBAL") ? "" : normalizeChannel(parts[1]);
        if (!scope.isEmpty() && !supportChannels.contains(scope)) {
            context.reply(numeric, "That is not a configured support channel.");
            return;
        }
        if (parts.length < 3 || parts[2].equalsIgnoreCase("LIST")) {
            Map<String, HelpTerm> scopedTerms = terms.getOrDefault(scope, new LinkedHashMap<>());
            context.reply(numeric, "Terms for " + (scope.isEmpty() ? "GLOBAL" : scope) + ": "
                    + (scopedTerms.isEmpty() ? "(none)" : String.join(", ",
                            scopedTerms.values().stream().map(HelpTerm::name).toList())));
            return;
        }
        String[] operation = parts[2].trim().split("\\s+", 2);
        String action = operation[0].toUpperCase(Locale.ROOT);
        String arguments = operation.length == 2 ? operation[1].trim() : "";
        if (action.equals("ADD")) {
            String[] fields = arguments.split("\\s+", 2);
            if (fields.length < 2 || !fields[0].matches("[A-Za-z0-9_-]{1,64}")
                    || fields[1].isBlank() || fields[1].length() > 1000
                    || fields[1].chars().anyMatch(Character::isISOControl)) {
                context.reply(numeric, "Usage: TERM <#channel|GLOBAL> ADD <name> <description>");
                return;
            }
            LinkedHashMap<String, HelpTerm> scopedTerms =
                    terms.computeIfAbsent(scope, ignored -> new LinkedHashMap<>());
            String termKey = key(fields[0]);
            if (scopedTerms.containsKey(termKey)) {
                context.reply(numeric, "Term " + fields[0] + " already exists for "
                        + (scope.isEmpty() ? "GLOBAL" : scope) + ".");
                return;
            }
            HelpTerm term = new HelpTerm(scope, fields[0], fields[1]);
            if (store != null) {
                store.addTerm(scope, term.name(), term.description());
            }
            scopedTerms.put(termKey, term);
            context.reply(numeric, "Term " + fields[0] + " added for "
                    + (scope.isEmpty() ? "GLOBAL" : scope) + ".");
        } else if (action.equals("DEL")) {
            if (arguments.isBlank()) {
                context.reply(numeric, "Usage: TERM <#channel|GLOBAL> DEL <name ...>");
                return;
            }
            LinkedHashMap<String, HelpTerm> scopedTerms =
                    terms.computeIfAbsent(scope, ignored -> new LinkedHashMap<>());
            String[] names = arguments.split("\\s+");
            if (names.length > 6) {
                context.reply(numeric, "TERM DEL accepts at most 6 names.");
                return;
            }
            for (String name : names) {
                HelpTerm removed = scopedTerms.get(key(name));
                if (removed == null) {
                    context.reply(numeric, "Term " + name + " was not found.");
                    continue;
                }
                if (store != null) {
                    store.deleteTerm(scope, removed.name());
                }
                termUsage.remove(new TermKey(scope, key(name)));
                scopedTerms.remove(key(name));
                context.reply(numeric, "Term " + removed.name() + " deleted.");
            }
        } else if (action.equals("GET")) {
            HelpTerm term = terms.getOrDefault(scope, new LinkedHashMap<>()).get(key(arguments));
            context.reply(numeric, term == null ? "Term " + arguments + " was not found."
                    : "(" + term.name() + "): " + term.description());
        } else if (action.equals("FIND")) {
            if (arguments.isBlank()) {
                context.reply(numeric, "Usage: TERM <#channel|GLOBAL> FIND <pattern>");
                return;
            }
            HelpTerm term = findTerm(scope, arguments);
            if (term == null) {
                context.reply(numeric, "No term found matching '" + clean(arguments) + "'.");
            } else {
                recordTermUse(term);
                context.reply(numeric, "(" + term.name() + "): " + term.description());
            }
        } else if (action.equals("LISTFULL")) {
            printTerms(context, numeric, scope, null, true);
        } else if (action.equals("LIST")) {
            String pattern = arguments.isBlank() ? "" : key(arguments);
            printTerms(context, numeric, scope, pattern, false);
        } else {
            context.reply(numeric, "Usage: TERM <#channel|GLOBAL> [LIST [pattern]|LISTFULL|FIND <pattern>|ADD <name> <description>|DEL <name ...>|GET <name>]");
        }
    }

    private void printTerms(ServiceContext context, String numeric, String scope, String pattern, boolean full) {
        List<HelpTerm> matches = terms.getOrDefault(scope, new LinkedHashMap<>()).values().stream()
                .filter(term -> pattern == null || pattern.isBlank()
                        || key(term.name()).contains(pattern) || key(term.description()).contains(pattern))
                .toList();
        context.reply(numeric, "Terms for " + (scope.isEmpty() ? "GLOBAL" : scope) + ":");
        for (HelpTerm term : matches.stream().limit(100).toList()) {
            context.reply(numeric, full ? "(" + term.name() + "): " + term.description() : term.name());
        }
        if (matches.isEmpty()) {
            context.reply(numeric, "(none)");
        } else if (matches.size() > 100) {
            context.reply(numeric, "Output limited to the first 100 of " + matches.size() + " terms.");
        }
    }

    private void termLookupCommand(ServiceContext context, String numeric, String command, String arguments) {
        String[] fields = arguments.isBlank() ? new String[0] : arguments.trim().split("\\s+");
        boolean advance = command.equals("?+");
        Boolean queueAction = command.equals("?") ? null : advance;
        if (queueAction != null && !requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        String channel = "";
        int argumentIndex = 0;
        if (fields.length > 0 && fields[0].startsWith("#")) {
            channel = normalizeChannel(fields[0]);
            argumentIndex++;
            if (!supportChannels.contains(channel)) {
                context.reply(numeric, "That is not a configured support channel.");
                return;
            }
        } else {
            P10User user = context.networkState().userByNumeric(numeric).orElse(null);
            channel = user == null ? "" : supportChannels.stream()
                    .filter(candidate -> isMember(context, candidate, numeric))
                    .findFirst().orElse("");
        }
        if (channel.isEmpty()) {
            context.reply(numeric, "Usage: " + command + " <#channel> <term> [nick ...]");
            return;
        }
        if (fields.length <= argumentIndex) {
            triggerTerm(context, channel, numeric, "", queueAction);
            return;
        }
        triggerTerm(context, channel, numeric, String.join(" ",
                java.util.Arrays.copyOfRange(fields, argumentIndex, fields.length)), queueAction);
    }

    private void termStats(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.OPER)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: TERMSTATS <#channel|GLOBAL>");
            return;
        }
        String scope = parts[1].equalsIgnoreCase("GLOBAL") ? "" : normalizeChannel(parts[1]);
        if (!scope.isEmpty() && !supportChannels.contains(scope)) {
            context.reply(numeric, "That is not a configured support channel.");
            return;
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        if (store != null) {
            store.termUsage(scope).forEach(entry -> counts.put(key(entry.name()), entry.uses()));
        } else {
            termUsage.forEach((key, uses) -> {
                if (key.channel().equals(scope)) {
                    counts.put(key.term(), uses);
                }
            });
        }
        List<Map.Entry<String, Long>> sorted = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(MAX_RESULTS).toList();
        context.reply(numeric, "Term usage for " + (scope.isEmpty() ? "GLOBAL" : scope) + ":");
        if (sorted.isEmpty()) {
            context.reply(numeric, "(no usage recorded)");
            return;
        }
        for (Map.Entry<String, Long> entry : sorted) {
            HelpTerm term = terms.getOrDefault(scope, new LinkedHashMap<>()).get(entry.getKey());
            context.reply(numeric, (term == null ? entry.getKey() : term.name()) + ": " + entry.getValue());
        }
    }

    private void recordTermUse(HelpTerm term) {
        if (store != null) {
            store.recordTermUse(term.channel(), term.name());
        } else {
            termUsage.merge(new TermKey(term.channel(), key(term.name())), 1L, Long::sum);
        }
    }

    private void triggerTerm(
            ServiceContext context, String channel, String numeric, String arguments, Boolean advance) {
        triggerTerm(context, channel, numeric, arguments, advance, false);
    }

    private void triggerTerm(
            ServiceContext context, String channel, String numeric, String arguments,
            Boolean advance, boolean postResponseToChannel) {
        if (Boolean.TRUE.equals(advance) && arguments.isBlank()) {
            next(context, numeric, new String[] {"NEXT", channel});
            return;
        }
        if (arguments.isBlank()) {
            context.reply(numeric, "Usage: ?? <term> [nick ...]");
            return;
        }
        String[] fields = arguments.split("\\s+");
        String query = fields[0];
        List<P10User> targets = new ArrayList<>();
        P10User actor = context.networkState().userByNumeric(numeric).orElse(null);
        boolean trialAccess = actor != null && level(actor).ordinal() >= Level.TRIAL.ordinal();
        if (advance != null && !requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        if (fields.length > 1 && trialAccess) {
            if (fields.length > 7) {
                context.reply(numeric, "A term trigger may target at most 6 users.");
                return;
            }
            for (int i = 1; i < fields.length; i++) {
                P10User target = context.networkState().userByNick(fields[i]).orElse(null);
                if (target == null || !isMember(context, channel, target.numeric())) {
                    context.reply(numeric, fields[i] + " is not currently in " + channel + ".");
                    return;
                }
                targets.add(target);
            }
        }
        HelpTerm match = findTerm(channel, query);
        if (match == null) {
            context.reply(numeric, "No term found matching '" + query + "'.");
            return;
        }
        recordTermUse(match);
        String response;
        if (targets.isEmpty()) {
            response = "(" + match.name() + "): " + match.description();
        } else {
            response = String.join(" ", targets.stream().map(P10User::nick).toList())
                    + ": (" + match.name() + ") " + match.description();
        }
        if (postResponseToChannel || !targets.isEmpty() || trialAccess) {
            context.sendChannelMessage(channel, response);
        } else {
            context.reply(numeric, response);
        }
        if (advance != null && !targets.isEmpty() && activeQueues.contains(channel)) {
            for (P10User target : targets) {
                removeFromQueue(channel, target.numeric());
                if (isMember(context, channel, target.numeric())
                        && context.networkState().channel(channel).orElseThrow().memberModes()
                                .getOrDefault(target.numeric(), Set.of()).contains('v')) {
                    context.setChannelMemberMode(channel, target.numeric(), 'v', false);
                }
            }
            if (Boolean.TRUE.equals(advance)) {
                for (int i = 0; i < targets.size()
                        && !waiting.getOrDefault(channel, new LinkedHashMap<>()).isEmpty(); i++) {
                    next(context, numeric, new String[] {"NEXT", channel});
                }
            }
        }
    }

    private HelpTerm findTerm(String channel, String query) {
        String termKey = key(query);
        HelpTerm localExact = terms.getOrDefault(channel, new LinkedHashMap<>()).get(termKey);
        if (localExact != null) {
            return localExact;
        }
        HelpTerm globalExact = terms.getOrDefault("", new LinkedHashMap<>()).get(termKey);
        if (globalExact != null) {
            return globalExact;
        }
        for (String scope : List.of(channel, "")) {
            for (HelpTerm term : terms.getOrDefault(scope, new LinkedHashMap<>()).values()) {
                if (key(term.name()).contains(termKey) || key(term.description()).contains(termKey)) {
                    return term;
                }
            }
        }
        return null;
    }

    private void loadTerms(String scope) {
        LinkedHashMap<String, HelpTerm> scopedTerms = terms.computeIfAbsent(scope, ignored -> new LinkedHashMap<>());
        for (HelpServStore.Term term : store.terms(scope)) {
            scopedTerms.put(key(term.name()), new HelpTerm(scope, term.name(), term.description()));
        }
    }

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.UserJoined joined) {
            String channel = key(joined.channel().name());
            if (supportChannels.contains(channel) && !joined.user().numeric().equals(context.serviceNumeric())) {
                lastActivity.put(new ActivityKey(channel, joined.user().numeric()), Instant.now().getEpochSecond());
            }
            if (supportChannels.contains(channel) && !joined.user().numeric().equals(context.serviceNumeric())) {
                reportWindows.computeIfAbsent(channel, ignored -> new ReportWindow()).joins++;
            }
            if (statsEnabled(channel) && !joined.user().numeric().equals(context.serviceNumeric())) {
                recordStats(channel, joined.user().accountName(), 0, 0, 1, 0, 0);
            }
            String welcome = channelSetting(channel, "welcome");
            if (supportChannels.contains(channel) && !welcome.isBlank()
                    && !joined.user().numeric().equals(context.serviceNumeric())) {
                context.reply(joined.user().numeric(), clean(welcome));
            }
            if (activeQueues.contains(channel) && !joined.user().numeric().equals(context.serviceNumeric())
                    && isQueueUser(joined.user())) {
                addToQueue(context, channel, joined.user());
            }
        } else if (event instanceof P10Event.UserParted parted) {
            String channel = key(parted.channel().name());
            lastActivity.remove(new ActivityKey(channel, parted.user().numeric()));
            removeFromQueue(channel, parted.user().numeric());
            maintainQueue(context, channel);
        } else if (event instanceof P10Event.UserKicked kicked) {
            String channel = key(kicked.channel().name());
            lastActivity.remove(new ActivityKey(channel, kicked.user().numeric()));
            removeFromQueue(channel, kicked.user().numeric());
            maintainQueue(context, channel);
        } else if (event instanceof P10Event.UserRemoved removed) {
            menuStates.remove(removed.user().numeric());
            if (removed.user().accountName().isBlank()) {
                temporaryBans.remove(temporaryBanKey(removed.user()));
            }
            removed.channels().forEach(channel -> {
                String name = key(channel.name());
                lastActivity.remove(new ActivityKey(name, removed.user().numeric()));
                removeFromQueue(name, removed.user().numeric());
                maintainQueue(context, name);
            });
        } else if (event instanceof P10Event.NickChanged changed) {
            replaceQueuedNick(changed.current());
        } else if (event instanceof P10Event.UserAccountChanged changed) {
            if (!isQueueUser(changed.current())) {
                supportChannels.forEach(channel -> {
                    removeFromQueue(channel, changed.current().numeric());
                    maintainQueue(context, channel);
                });
            }
        } else if (event instanceof P10Event.UserModesChanged changed) {
            if (!isQueueUser(changed.current())) {
                supportChannels.forEach(channel -> {
                    removeFromQueue(channel, changed.current().numeric());
                    maintainQueue(context, channel);
                });
            }
        } else if (event instanceof P10Event.MessageReceived received && !received.notice()) {
            String channel = key(received.target());
            if (received.target().startsWith("#") && supportChannels.contains(channel)
                    && !received.sourceNumeric().equals(context.serviceNumeric())) {
                lastActivity.put(new ActivityKey(channel, received.sourceNumeric()),
                        Instant.now().getEpochSecond());
            }
            recordMessageStats(context, received);
            boolean censored = censorMessage(context, received);
            if (!censored) {
                handleChannelTrigger(context, received);
            }
        }
    }

    private void handleChannelTrigger(ServiceContext context, P10Event.MessageReceived received) {
        String channel = key(received.target());
        String message = received.message().trim();
        if (!received.target().startsWith("#") || !channelCommandsEnabled(channel) || !message.startsWith("?")) {
            return;
        }
        P10User sender = context.networkState().userByNumeric(received.sourceNumeric()).orElse(null);
        if (sender == null || !isMember(context, channel, sender.numeric())) {
            return;
        }
        String payload = message.substring(1).trim();
        ServiceContext commandContext = channelCommandContext(context, received.target(), received.sourceNumeric());
        if (payload.startsWith("?+") || payload.startsWith("?-")) {
            boolean advance = payload.charAt(1) == '+';
            triggerTerm(commandContext, channel, received.sourceNumeric(), payload.substring(2).trim(), advance);
        } else if (payload.startsWith("?")) {
            triggerTerm(commandContext, channel, received.sourceNumeric(),
                    payload.substring(1).trim(), null, true);
        } else {
            String command = payload.startsWith("?") ? payload.substring(1).trim() : payload;
            if (!command.isEmpty()) {
                onMessage(commandContext, received.sourceNumeric(), received.sourceNick(), command);
            }
        }
    }

    @Override
    public synchronized List<String> burstChannels() {
        return List.copyOf(supportChannels);
    }

    @Override
    public synchronized void onTimer(ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        for (Map.Entry<String, LinkedHashMap<String, QueueEntry>> channelQueue : waiting.entrySet()) {
            channelQueue.getValue().entrySet().removeIf(entry -> {
                if (now - entry.getValue().queuedAt() <= 7 * 60) {
                    return false;
                }
                context.reply(entry.getKey(), "Your support queue entry for " + channelQueue.getKey()
                        + " expired because of inactivity.");
                return true;
            });
        }
        for (String channel : supportChannels) {
            P10Channel snapshot = context.networkState().channel(channel).orElse(null);
            if (snapshot != null && snapshot.memberNumerics().contains(context.serviceNumeric())) {
                nextJoinAttempt.remove(channel);
            } else if (now >= nextJoinAttempt.getOrDefault(channel, 0L)) {
                nextJoinAttempt.put(channel, now + 30);
                context.joinChannel(channel);
            }
            if (snapshot == null) {
                continue;
            }
            if (activeQueues.contains(channel)) {
                for (String numeric : snapshot.memberNumerics()) {
                    if (!numeric.equals(context.serviceNumeric())
                            && !waiting.getOrDefault(channel, new LinkedHashMap<>()).containsKey(numeric)
                            && !beingHelped.getOrDefault(channel, new LinkedHashMap<>()).containsKey(numeric)) {
                        context.networkState().userByNumeric(numeric)
                                .filter(this::isQueueUser)
                                .ifPresent(user -> addToQueue(context, channel, user));
                    }
                }
                maintainQueue(context, channel);
            }
            enforceIdleKick(context, channel, snapshot, now);
        }
        temporaryBans.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (now >= nextReportAt) {
            nextReportAt = (now / 300 + 1) * 300;
            sendReports(context);
        }
    }

    private void showHelp(ServiceContext context, String numeric, String request) {
        if (!request.isEmpty()) {
            HelpCommand command = findCommand(request);
            if (command != null) {
                showCommand(context, numeric, request);
                return;
            }
        }
        if (menu == null) {
            if (request.isEmpty()) {
                if (topics.isEmpty()) {
                    context.reply(numeric, "No help topics are configured.");
                } else {
                            List<String> visibleTopics = topics.keySet().stream().limit(MAX_RESULTS).toList();
                    context.reply(numeric, "Help topics: " + String.join(", ", visibleTopics)
                            + (topics.size() > visibleTopics.size() ? " (showing first 10)" : ""));
                }
                return;
            }
            String topic = findTopic(request);
            if (topic == null) {
                context.reply(numeric, "No help topic named " + clean(request) + ".");
                return;
            }
            showText(context, numeric, topics.get(topic));
            return;
        }
        if (request.isEmpty()) {
            showEntry(context, numeric, menu.root());
            return;
        }
        if (request.matches("\\d+")) {
            selectMenu(context, numeric, request);
            return;
        }
        HelpMenu.Entry alias = menu.alias(request);
        if (alias != null) {
            showEntry(context, numeric, alias);
            return;
        }
        String topic = findTopic(request);
        if (topic != null) {
            showText(context, numeric, topics.get(topic));
            return;
        }
        context.reply(numeric, "Unknown help selection. Send HELP to restart the menu.");
    }

    private void selectMenu(ServiceContext context, String numeric, String selection) {
        if (menu == null) {
            context.reply(numeric, "Menu selections require a configured HelpServ help file.");
            return;
        }
        HelpMenu.Entry current = menuStates.getOrDefault(numeric, menu.root());
        int selected;
        try {
            selected = Integer.parseInt(selection);
        } catch (NumberFormatException ex) {
            context.reply(numeric, "Invalid menu selection.");
            return;
        }
        if (selected == 0) {
            if (current.parent() == null) {
                context.reply(numeric, "You are already at the start of the help menu.");
                return;
            }
            showEntry(context, numeric, current.parent());
            return;
        }
        if (selected < 1 || selected > current.children().size()) {
            context.reply(numeric, current.children().isEmpty()
                    ? "This topic has no further options. Select 0 to return to the previous menu."
                    : "Choose a number from 1 to " + current.children().size() + ", or 0 to go back.");
            return;
        }
        showEntry(context, numeric, current.children().get(selected - 1));
    }

    private void showEntry(ServiceContext context, String numeric, HelpMenu.Entry entry) {
        menuStates.put(numeric, entry);
        for (String line : entry.text()) {
            context.reply(numeric, clean(line));
        }
        List<HelpMenu.Entry> children = entry.children();
        for (int index = 0; index < children.size(); index++) {
            context.reply(numeric, (index + 1) + ") " + clean(children.get(index).title()));
        }
        if (children.isEmpty()) {
            context.reply(numeric, "End of this topic. Send HELP to restart or 0 to go back.");
        }
    }

    private void search(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2 || parts[1].isBlank()) {
            context.reply(numeric, "Usage: SEARCH <text>");
            return;
        }
        String query = parts[1].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        topics.forEach((topic, text) -> {
            if (topic.toLowerCase(Locale.ROOT).contains(query)
                    || text.toLowerCase(Locale.ROOT).contains(query)) {
                matches.add(topic);
            }
        });
        if (menu != null) {
            menu.search(query).stream().map(HelpMenu.Entry::title).forEach(matches::add);
        }
        List<String> visibleMatches = matches.stream().distinct().limit(MAX_RESULTS).toList();
        context.reply(numeric, visibleMatches.isEmpty()
                ? "No help topics matched."
                : "Matching topics: " + String.join(", ", visibleMatches)
                        + (matches.size() > visibleMatches.size() ? " (showing first 10)" : ""));
    }

    private void showCommands(ServiceContext context, String numeric, String[] parts) {
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        Level userLevel = user == null ? Level.USER : level(user);
        Level requestedLevel = userLevel;
        if (parts.length > 1) {
            try {
                requestedLevel = Level.valueOf(parts[1].toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                context.reply(numeric, "Usage: SHOWCOMMANDS [IMPROPER|USER|PEON|FRIEND|TRIAL|STAFF|OPER|ADMIN]");
                return;
            }
            if (requestedLevel.ordinal() > userLevel.ordinal()) {
                context.reply(numeric, "You cannot list commands for a higher HelpServ level.");
                return;
            }
        }
        Level visibleLevel = requestedLevel;
        context.reply(numeric, "HelpServ commands by required level:");
        for (Level requiredLevel : Level.values()) {
            if (requiredLevel.ordinal() > visibleLevel.ordinal()) {
                break;
            }
            List<ServiceCommandHelp.Command> levelCommands = COMMANDS.stream()
                    .filter(command -> command.requiredLevel() == requiredLevel)
                    .map(HelpCommand::details)
                    .sorted(java.util.Comparator.comparing(
                            ServiceCommandHelp.Command::name, String.CASE_INSENSITIVE_ORDER))
                    .toList();
            if (levelCommands.isEmpty()) {
                continue;
            }
            context.reply(numeric, requiredLevel.name().toLowerCase(Locale.ROOT) + ":");
            int commandWidth = levelCommands.stream()
                    .map(ServiceCommandHelp.Command::name)
                    .mapToInt(String::length)
                    .max().orElse(0);
            for (ServiceCommandHelp.Command command : levelCommands) {
                String name = command.name().toUpperCase(Locale.ROOT);
                context.reply(numeric, name + " ".repeat(commandWidth - name.length())
                        + "  -  " + command.description());
            }
        }
        context.reply(numeric, "Use HELP <command> for details.");
    }

    private void showCommand(ServiceContext context, String numeric, String name) {
        HelpCommand command = findCommand(name);
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (command == null || user == null || level(user).ordinal() < command.requiredLevel().ordinal()) {
            context.reply(numeric, "No detailed help for " + clean(name) + " in HelpServ.");
            return;
        }
        ServiceCommandHelp.showCommandDetails(context, numeric, command.details().usage(),
                List.of(command.details().description(),
                        "Required HelpServ level: " + command.requiredLevel().name().toLowerCase(Locale.ROOT) + "."));
    }

    private void listAliases(ServiceContext context, String numeric) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        List<String> aliases = menu == null ? List.of() : menu.aliases();
        context.reply(numeric, aliases.isEmpty() ? "No help-menu aliases are configured."
                : "Help-menu aliases: " + String.join(", ", aliases));
    }

    private void whoAmI(ServiceContext context, String numeric) {
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (user == null) {
            context.reply(numeric, "Your network user could not be verified.");
            return;
        }
        context.reply(numeric, "You are " + user.nick() + ".");
        context.reply(numeric, "Your HelpServ level is " + level(user).name().toLowerCase(Locale.ROOT) + ".");
        context.reply(numeric, user.accountName().isBlank()
                ? "You do not have an authenticated account."
                : "Your account name is " + clean(user.accountName()) + ".");
        for (String channel : supportChannels) {
            int position = queuePosition(channel, numeric);
            if (position > 0) {
                context.reply(numeric, "You are at queue position " + position + " on " + channel + ".");
            } else if (beingHelped.getOrDefault(channel, new LinkedHashMap<>()).containsKey(numeric)) {
                context.reply(numeric, "You are currently receiving support on " + channel + ".");
            }
        }
        if (!user.accountName().isBlank()) {
            List<HelpServStore.Ticket> userTickets = supportChannels.stream()
                    .filter(this::ticketsEnabled)
                    .map(channel -> findTicket(channel, user.accountName()))
                    .filter(java.util.Objects::nonNull)
                    .toList();
            for (HelpServStore.Ticket ticket : userTickets) {
                context.reply(numeric, "You have an invite ticket for " + ticket.channel() + " that expires in "
                        + formatDuration(ticket.expiresAt() - Instant.now().getEpochSecond()) + ".");
            }
        }
    }

    private void whoIs(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: WHOIS <nick ...>");
            return;
        }
        String nickList = parts.length > 2 ? parts[1] + " " + parts[2] : parts[1];
        String[] nicks = nickList.trim().split("\\s+");
        if (nicks.length > 10) {
            context.reply(numeric, "WHOIS accepts at most 10 nicknames at a time.");
            return;
        }
        for (String nick : nicks) {
            P10User target = context.networkState().userByNick(nick).orElse(null);
            if (target == null) {
                context.reply(numeric, "User " + nick + " is not online.");
                continue;
            }
            String targetLevel = level(target).name().toLowerCase(Locale.ROOT);
            context.reply(numeric, "User " + target.nick() + " has HelpServ level " + targetLevel + ".");
            context.reply(numeric, target.accountName().isBlank()
                    ? "User " + target.nick() + " does not have an authenticated account."
                    : "User " + target.nick() + " has account " + clean(target.accountName()) + ".");
            for (String channel : supportChannels) {
                int position = queuePosition(channel, target.numeric());
                if (position > 0) {
                    context.reply(numeric, "User " + target.nick() + " is at queue position "
                            + position + " on " + channel + ".");
                } else if (beingHelped.getOrDefault(channel, new LinkedHashMap<>())
                        .containsKey(target.numeric())) {
                    context.reply(numeric, "User " + target.nick() + " is receiving support on " + channel + ".");
                }
            }
        }
    }

    private void channelMembers(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null) {
            context.reply(numeric, "Channel " + channel + " is not currently on the network.");
            return;
        }
        context.reply(numeric, "Users for channel " + channel + ":");
        List<P10User> members = snapshot.memberNumerics().stream()
                .map(member -> context.networkState().userByNumeric(member).orElse(null))
                .filter(java.util.Objects::nonNull)
                .sorted(java.util.Comparator.comparing(P10User::nick, String.CASE_INSENSITIVE_ORDER))
                .toList();
        for (P10User member : members.stream().limit(100).toList()) {
            Set<Character> modes = snapshot.memberModes().getOrDefault(member.numeric(), Set.of());
            String prefix = modes.contains('o') ? "@" : modes.contains('v') ? "+" : "";
            String account = member.accountName().isBlank() ? "-" : clean(member.accountName());
            context.reply(numeric, prefix + member.nick() + " (" + account + ", "
                    + level(member).name().toLowerCase(Locale.ROOT) + ")");
        }
        if (members.size() > 100) {
            context.reply(numeric, "Output limited to the first 100 of " + members.size() + " users.");
        }
        context.reply(numeric, "Listed " + members.size() + " users for " + channel + ".");
    }

    private void status(ServiceContext context, String numeric) {
        if (!requireLevel(context, numeric, Level.OPER)) {
            return;
        }
        long queued = waiting.values().stream().mapToLong(Map::size).sum();
        long active = beingHelped.values().stream().mapToLong(Map::size).sum();
        long termsCount = terms.values().stream().mapToLong(Map::size).sum();
        context.reply(numeric, "HelpServ service 1.0-SNAPSHOT (JServ), up "
                + formatDuration(Instant.now().getEpochSecond() - startedAt) + ".");
        context.reply(numeric, "Users " + context.networkState().users().size() + ", channels "
                + context.networkState().channels().size() + ", support channels " + supportChannels.size()
                + ", staff accounts " + staffLevels.size() + ".");
        context.reply(numeric, "Active queues " + activeQueues.size() + ", waiting " + queued
                + ", being helped " + active + ", terms " + termsCount + ".");
    }

    private void manageChannel(ServiceContext context, String numeric, String[] parts, boolean adding) {
        if (!requireLevel(context, numeric, Level.ADMIN)) {
            return;
        }
        String operation = adding ? "ADDCHAN" : "DELCHAN";
        if (parts.length != 2) {
            context.reply(numeric, "Usage: " + operation + " <#channel>");
            return;
        }
        String channel = normalizeChannel(parts[1]);
        if (!channel.matches("#[A-Za-z0-9_\\-\\[\\]{}|`^]{1,63}")) {
            context.reply(numeric, "Invalid support channel name.");
            return;
        }
        if (isForbiddenChannel(channel)) {
            context.reply(numeric, channel + " is reserved and HelpServ will not join it.");
            return;
        }
        if (adding) {
            if (supportChannels.contains(channel)) {
                context.reply(numeric, channel + " is already managed by HelpServ.");
                return;
            }
            if (store != null) {
                store.seedQueueChannels(List.of(channel), List.of());
                store.seedChannelCommands(List.of(channel));
                store.setSupportChannel(channel, true);
            }
            supportChannels.add(channel);
            Map<String, String> settings = channelSettings.computeIfAbsent(channel, ignored -> new LinkedHashMap<>());
            settings.putIfAbsent("queue", "off");
            settings.putIfAbsent("commands", "on");
            if ("on".equals(settings.get("queue"))) {
                activeQueues.add(channel);
            }
            if (store != null) {
                for (HelpServStore.CensorEntry entry : store.censors(channel)) {
                    censorRules.computeIfAbsent(channel, ignored -> new LinkedHashMap<>())
                            .put(key(entry.pattern()), censorRule(entry.pattern(), entry.type(), entry.reason()));
                }
                loadTerms(channel);
            } else {
                terms.computeIfAbsent(channel, ignored -> new LinkedHashMap<>());
            }
            nextJoinAttempt.remove(channel);
            context.reply(numeric, "HelpServ will now manage and join " + channel + ".");
            if (!isMember(context, channel, context.serviceNumeric())) {
                context.joinChannel(channel);
            }
        } else {
            if (!supportChannels.contains(channel)) {
                context.reply(numeric, channel + " is not managed by HelpServ.");
                return;
            }
            if (store != null) {
                store.setSupportChannel(channel, false);
            }
            supportChannels.remove(channel);
            activeQueues.remove(channel);
            waiting.remove(channel);
            beingHelped.remove(channel);
            nextJoinAttempt.remove(channel);
            context.reply(numeric, "HelpServ has stopped managing " + channel + ".");
            if (isMember(context, channel, context.serviceNumeric())) {
                context.partChannel(channel, "HelpServ channel removed");
            }
        }
    }

    private void listManagedChannels(ServiceContext context, String numeric) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (supportChannels.isEmpty()) {
            context.reply(numeric, "HelpServ does not manage any channels.");
            return;
        }
        context.reply(numeric, "HelpServ-managed channels: " + String.join(", ",
                supportChannels.stream().sorted().toList()));
    }

    private int queuePosition(String channel, String numeric) {
        int position = 1;
        for (String queuedNumeric : waiting.getOrDefault(channel, new LinkedHashMap<>()).keySet()) {
            if (queuedNumeric.equals(numeric)) {
                return position;
            }
            position++;
        }
        return -1;
    }

    private void setStaffLevel(ServiceContext context, String numeric, String command, String[] parts) {
        Level level = Level.valueOf(command);
        Level required = switch (level) {
            case ADMIN -> Level.ADMIN;
            case OPER, TRIAL, STAFF -> Level.OPER;
            case IMPROPER, FRIEND, PEON -> Level.STAFF;
            case USER -> Level.ADMIN;
        };
        if (!requireLevel(context, numeric, required)) {
            return;
        }
        String account = accountArgument(context, numeric, parts);
        if (account == null) {
            return;
        }
        if (store == null) {
            context.reply(numeric, "HelpServ account storage is unavailable.");
            return;
        }
        P10User actor = context.networkState().userByNumeric(numeric).orElseThrow();
        Level currentTargetLevel = staffLevels.getOrDefault(key(account), Level.USER);
        if (currentTargetLevel.ordinal() > level(actor).ordinal()) {
            context.reply(numeric, "You cannot change an account with a higher HelpServ level.");
            return;
        }
        store.setLevel(account, level.name(), Instant.now().getEpochSecond());
        staffLevels.put(key(account), level);
        context.reply(numeric, clean(account) + " is now HelpServ "
                + level.name().toLowerCase(Locale.ROOT) + ".");
    }

    private void deleteStaffAccount(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.OPER)) {
            return;
        }
        String account = accountArgument(context, numeric, parts);
        if (account == null) {
            return;
        }
        if (store == null) {
            context.reply(numeric, "HelpServ account storage is unavailable.");
            return;
        }
        Level actorLevel = level(context.networkState().userByNumeric(numeric).orElseThrow());
        if (staffLevels.getOrDefault(key(account), Level.USER).ordinal() > actorLevel.ordinal()) {
            context.reply(numeric, "You cannot delete an account with a higher HelpServ level.");
            return;
        }
        if (staffLevels.remove(key(account)) == null || !store.delete(account)) {
            context.reply(numeric, "No HelpServ account named " + clean(account) + ".");
            return;
        }
        context.reply(numeric, "HelpServ account " + clean(account) + " deleted.");
    }

    private void listStaffAccounts(ServiceContext context, String numeric) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (staffLevels.isEmpty()) {
            context.reply(numeric, "No HelpServ staff accounts are configured.");
            return;
        }
        staffLevels.entrySet().stream().sorted(Map.Entry.comparingByKey()).limit(50)
                .forEach(entry -> context.reply(numeric,
                        entry.getKey() + " (" + entry.getValue().name().toLowerCase(Locale.ROOT) + ")"));
    }

    private static String accountArgument(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2) {
            context.reply(numeric, "Usage: " + parts[0].toUpperCase(Locale.ROOT) + " <account>");
            return null;
        }
        String account = parts[1].trim();
        if (account.startsWith("#")) {
            account = account.substring(1);
        }
        if (account.isEmpty() || account.length() > 128
                || account.chars().anyMatch(Character::isWhitespace)
                || account.chars().anyMatch(Character::isISOControl)) {
            context.reply(numeric, "Invalid HelpServ account name.");
            return null;
        }
        return account;
    }

    private void enqueueCommand(ServiceContext context, String numeric, String[] parts) {
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        String channel = requestedChannel(context, numeric, parts);
        if (user == null || channel == null) {
            return;
        }
        if (!activeQueues.contains(channel)) {
            context.reply(numeric, "The support queue is not active on " + channel + ".");
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before entering its queue.");
            return;
        }
        addToQueue(context, channel, user);
    }

    private void dequeueCommand(ServiceContext context, String numeric, String[] parts) {
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        boolean removed = removeFromQueue(channel, numeric);
        context.reply(numeric, removed ? "You have left the queue for " + channel + "."
                : "You are not in the queue for " + channel + ".");
    }

    private void queueStatus(ServiceContext context, String numeric, String[] parts) {
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        LinkedHashMap<String, QueueEntry> queued = waiting.getOrDefault(channel, new LinkedHashMap<>());
        LinkedHashMap<String, QueueEntry> active = beingHelped.getOrDefault(channel, new LinkedHashMap<>());
        context.reply(numeric, "Queue " + channel + ": " + (activeQueues.contains(channel) ? "active" : "inactive")
                + ", waiting " + queued.size() + ", being helped " + active.size() + ".");
        int position = 1;
        for (QueueEntry entry : queued.values()) {
            context.reply(numeric, position++ + ". " + entry.nick());
        }
        for (QueueEntry entry : active.values()) {
            context.reply(numeric, "Being helped: " + entry.nick());
        }
    }

    private void next(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before serving its queue.");
            return;
        }
        int amount = 1;
        if (parts.length > 2) {
            try {
                amount = Integer.parseInt(parts[2]);
            } catch (NumberFormatException ex) {
                context.reply(numeric, "Usage: NEXT <#channel> [amount 1-25]");
                return;
            }
            if (amount < 1 || amount > 25) {
                context.reply(numeric, "Usage: NEXT <#channel> [amount 1-25]");
                return;
            }
        }
        int promoted = 0;
        for (; promoted < amount && promoteNext(context, channel, numeric, false) != null; promoted++) {
            // Promote the requested number of queue entries.
        }
        if (promoted == 0) {
            context.reply(numeric, "There are no users waiting in " + channel + ".");
        }
        maintainQueue(context, channel);
    }

    private QueueEntry promoteNext(ServiceContext context, String channel, String actorNumeric, boolean automatic) {
        LinkedHashMap<String, QueueEntry> queue = waiting.getOrDefault(channel, new LinkedHashMap<>());
        QueueEntry next = null;
        var iterator = queue.entrySet().iterator();
        while (iterator.hasNext()) {
            QueueEntry entry = iterator.next().getValue();
            P10User user = context.networkState().userByNumeric(entry.numeric()).orElse(null);
            if (user == null || !isQueueUser(user) || !isMember(context, channel, entry.numeric())) {
                iterator.remove();
                continue;
            }
            next = entry;
            break;
        }
        if (next == null) {
            return null;
        }
        queue.remove(next.numeric());
        beingHelped.computeIfAbsent(channel, ignored -> new LinkedHashMap<>()).put(next.numeric(), next);
        if (!context.networkState().channel(channel).orElseThrow().memberModes()
                .getOrDefault(next.numeric(), Set.of()).contains('v')) {
            context.setChannelMemberMode(channel, next.numeric(), 'v', true);
        }
        if (automatic) {
            context.reply(next.numeric(), "You have been advanced in the support queue for " + channel + ".");
            context.sendChannelMessage(channel, next.nick() + " has been advanced in the support queue.");
        } else {
            context.reply(next.numeric(), "A helper is ready to assist you in " + channel + ".");
            context.sendChannelMessage(channel, next.nick() + ", a helper is ready to assist you.");
            context.reply(actorNumeric, "Now helping " + next.nick() + ". Use DONE " + channel + " " + next.nick()
                    + " when the request is complete.");
        }
        return next;
    }

    private void queueCommand(ServiceContext context, String numeric, String[] parts) {
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length < 3 || parts[2].isBlank()) {
            queueStatus(context, numeric, new String[] {"QUEUE", channel});
            return;
        }
        String[] operation = parts[2].trim().split("\\s+", 2);
        String action = operation[0].toUpperCase(Locale.ROOT);
        String argument = operation.length > 1 ? operation[1] : "";
        switch (action) {
            case "SUMMARY", "LIST" -> queueStatus(context, numeric, new String[] {"QUEUE", channel});
            case "ON" -> setQueue(context, numeric, new String[] {"QUEUEON", channel}, true);
            case "OFF" -> setQueue(context, numeric, new String[] {"QUEUEOFF", channel}, false);
            case "NEXT" -> next(context, numeric,
                    argument.isBlank() ? new String[] {"NEXT", channel}
                            : new String[] {"NEXT", channel, argument});
            case "DONE" -> done(context, numeric,
                    argument.isBlank() ? new String[] {"DONE", channel}
                            : new String[] {"DONE", channel, argument});
            case "MAINTAIN" -> autoQueue(context, numeric,
                    argument.isBlank() ? new String[] {"AUTOQUEUE", channel}
                            : new String[] {"AUTOQUEUE", channel, argument});
            case "RESET" -> resetQueue(context, numeric, channel);
            default -> context.reply(numeric,
                    "Usage: QUEUE <#channel> [SUMMARY|LIST|ON|OFF|NEXT [amount]|DONE <nick>|MAINTAIN [amount]|RESET]");
        }
    }

    private void autoQueue(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Autoqueue for " + channel + " is " + autoQueueTarget(channel) + ".");
            return;
        }
        int target;
        try {
            target = Integer.parseInt(parts[2]);
        } catch (NumberFormatException ex) {
            context.reply(numeric, "Usage: AUTOQUEUE <#channel> [amount 0-25]");
            return;
        }
        if (target < 0 || target > 25) {
            context.reply(numeric, "Usage: AUTOQUEUE <#channel> [amount 0-25]");
            return;
        }
        setChannelSetting(channel, "autoqueue", Integer.toString(target));
        if (target > 0) {
            activeQueues.add(channel);
            setChannelSetting(channel, "queue", "on");
        }
        context.reply(numeric, target == 0 ? "Autoqueue disabled for " + channel + "."
                : "Autoqueue for " + channel + " set to " + target + ".");
        maintainQueue(context, channel);
    }

    private int autoQueueTarget(String channel) {
        String value = channelSetting(channel, "autoqueue");
        if (value.isBlank()) {
            return 0;
        }
        try {
            int target = Integer.parseInt(value);
            if (target < 0 || target > 25) {
                throw new IllegalStateException("Invalid stored HelpServ autoqueue value for " + channel);
            }
            return target;
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Invalid stored HelpServ autoqueue value for " + channel, ex);
        }
    }

    private void maintainQueue(ServiceContext context, String channel) {
        int target = autoQueueTarget(channel);
        if (target == 0 || !activeQueues.contains(channel)) {
            return;
        }
        LinkedHashMap<String, QueueEntry> active = beingHelped.computeIfAbsent(channel,
                ignored -> new LinkedHashMap<>());
        while (active.size() < target && promoteNext(context, channel, context.serviceNumeric(), true) != null) {
            active = beingHelped.get(channel);
        }
    }

    private void resetQueue(ServiceContext context, String numeric, String channel) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before resetting its queue.");
            return;
        }
        for (String user : new ArrayList<>(beingHelped.getOrDefault(channel, new LinkedHashMap<>()).keySet())) {
            if (isMember(context, channel, user)) {
                context.setChannelMemberMode(channel, user, 'v', false);
            }
        }
        beingHelped.remove(channel);
        waiting.remove(channel);
        context.sendChannelMessage(channel, "The support queue has been reset.");
        context.reply(numeric, "Queue for " + channel + " has been reset.");
    }

    private void done(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: DONE <#channel> <nick>");
            return;
        }
        String channel = normalizeChannel(parts[1]);
        if (!supportChannels.contains(channel)) {
            context.reply(numeric, "That is not a configured support channel.");
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before closing a support request.");
            return;
        }
        P10User target = context.networkState().userByNick(parts[2]).orElse(null);
        QueueEntry assignment = target == null ? null
                : beingHelped.getOrDefault(channel, new LinkedHashMap<>()).remove(target.numeric());
        if (assignment == null) {
            context.reply(numeric, "That user is not currently being helped in " + channel + ".");
            return;
        }
        if (isMember(context, channel, assignment.numeric())) {
            context.setChannelMemberMode(channel, assignment.numeric(), 'v', false);
        }
        context.reply(assignment.numeric(), "Your support request has been marked complete.");
        context.sendChannelMessage(channel, assignment.nick() + "'s support request is complete.");
        context.reply(numeric, "Finished helping " + assignment.nick() + ".");
        maintainQueue(context, channel);
    }

    private void setQueue(ServiceContext context, String numeric, String[] parts, boolean enabled) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (enabled) {
            activeQueues.add(channel);
            context.reply(numeric, "Support queue enabled on " + channel + ".");
        } else {
            activeQueues.remove(channel);
            waiting.remove(channel);
            beingHelped.remove(channel);
            context.reply(numeric, "Support queue disabled on " + channel + ".");
        }
        setChannelSetting(channel, "queue", enabled ? "on" : "off");
    }

    private void channelConfig(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length == 2) {
            context.reply(numeric, "Channel configuration for " + channel + ": queue "
                    + (activeQueues.contains(channel) ? "on" : "off") + ", tickets "
                    + (ticketsEnabled(channel) ? "on" : "off") + ", censor "
                    + (censorEnabled(channel) ? "on" : "off") + ", stats "
                    + (statsEnabled(channel) ? "on" : "off") + ", commands "
                    + (channelCommandsEnabled(channel) ? "on" : "off"));
            return;
        }
        String[] arguments = parts[2].trim().split("\\s+", 2);
        if (arguments.length != 2
                || !(arguments[0].equalsIgnoreCase("QUEUE") || arguments[0].equalsIgnoreCase("TICKET")
                        || arguments[0].equalsIgnoreCase("CENSOR") || arguments[0].equalsIgnoreCase("STATS")
                        || arguments[0].equalsIgnoreCase("COMMANDS"))
                || !(arguments[1].equalsIgnoreCase("ON") || arguments[1].equalsIgnoreCase("OFF"))) {
            context.reply(numeric, "Usage: CHANCONF <#channel> QUEUE|TICKET|CENSOR|STATS|COMMANDS ON|OFF");
            return;
        }
        boolean enabled = arguments[1].equalsIgnoreCase("ON");
        if (arguments[0].equalsIgnoreCase("QUEUE")) {
            setQueue(context, numeric, new String[] {"CHANCONF", channel}, enabled);
        } else {
            String setting = arguments[0].equalsIgnoreCase("CENSOR") ? "censor"
                    : arguments[0].equalsIgnoreCase("STATS") ? "stats"
                    : arguments[0].equalsIgnoreCase("COMMANDS") ? "commands" : "tickets";
            setChannelSetting(channel, setting, enabled ? "on" : "off");
            String settingName = switch (arguments[0].toUpperCase(Locale.ROOT)) {
                case "TICKET" -> "Invite tickets";
                case "CENSOR" -> "Message censor";
                case "COMMANDS" -> "Channel commands";
                default -> "Statistics";
            };
            context.reply(numeric, settingName + " " + (enabled ? "enabled" : "disabled") + " on " + channel + ".");
        }
    }

    private void welcome(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length < 3) {
            String current = channelSetting(channel, "welcome");
            context.reply(numeric, "Welcome message for " + channel + ": "
                    + (current.isBlank() ? "(not set)" : clean(current)));
            return;
        }
        if (!parts[2].equalsIgnoreCase("CLEAR") && parts[2].length() > 350) {
            context.reply(numeric, "Welcome messages may not exceed 350 characters.");
            return;
        }
        String message = parts[2].equalsIgnoreCase("CLEAR") ? "" : clean(parts[2]).trim();
        setChannelSetting(channel, "welcome", message);
        context.reply(numeric, message.isEmpty() ? "Welcome message cleared for " + channel + "."
                : "Welcome message updated for " + channel + ".");
    }

    private void topic(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null) {
            context.reply(numeric, "Channel " + channel + " is not currently on the network.");
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Topic for " + channel + ": "
                    + (snapshot.topic().isBlank() ? "(not set)" : clean(snapshot.topic())));
            return;
        }
        String topic;
        if (parts[2].equalsIgnoreCase("CLEAR")) {
            topic = "";
        } else if (parts[2].regionMatches(true, 0, "SET ", 0, 4)) {
            String requestedTopic = parts[2].substring(4);
            if (requestedTopic.length() > 300) {
                context.reply(numeric, "Channel topics may not exceed 300 characters.");
                return;
            }
            topic = clean(requestedTopic).trim();
        } else {
            context.reply(numeric, "Usage: TOPIC <#channel> SET <text>|CLEAR");
            return;
        }
        if (!snapshot.memberNumerics().contains(context.serviceNumeric())) {
            context.reply(numeric, "HelpServ must join " + channel + " before changing its topic.");
            return;
        }
        context.setChannelTopic(channel, topic);
        context.reply(numeric, topic.isEmpty() ? "Topic cleared for " + channel + "."
                : "Topic updated for " + channel + ".");
    }

    private void kick(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: KICK <#channel> <nick> [reason]");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before kicking users.");
            return;
        }
        String[] targetAndReason = parts[2].split("\\s+", 2);
        P10User target = context.networkState().userByNick(targetAndReason[0]).orElse(null);
        if (target == null || !isMember(context, channel, target.numeric())) {
            context.reply(numeric, "That user is not currently on " + channel + ".");
            return;
        }
        if (level(target).ordinal() >= Level.TRIAL.ordinal()) {
            context.reply(numeric, "You may only kick users below the trial level.");
            return;
        }
        String reason = targetAndReason.length == 2 ? clean(targetAndReason[1]).trim() : "out";
        context.kickUser(channel, target.numeric(), reason.isEmpty() ? "out" : reason);
        context.reply(numeric, target.nick() + " has been kicked from " + channel + ".");
    }

    private void channelBan(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null || !snapshot.memberNumerics().contains(numeric)) {
            context.reply(numeric, "Join " + channel + " before managing channel bans.");
            return;
        }
        if (!hasOperatorStatus(snapshot.memberModes().getOrDefault(context.serviceNumeric(), Set.of()))) {
            context.reply(numeric, "HelpServ needs channel operator status to manage bans in " + channel + ".");
            return;
        }
        if (parts.length < 3) {
            List<String> bans = snapshot.modeParameters().getOrDefault('b', List.of());
            context.reply(numeric, "Channel bans for " + channel + ": "
                    + (bans.isEmpty() ? "(none)" : String.join(", ", bans.stream().limit(50).toList())));
            return;
        }
        String[] arguments = parts[2].trim().split("\\s+");
        String action = arguments[0].toUpperCase(Locale.ROOT);
        if (action.equals("LIST")) {
            String pattern = arguments.length > 1 ? arguments[1].toLowerCase(Locale.ROOT) : "";
            List<String> bans = snapshot.modeParameters().getOrDefault('b', List.of()).stream()
                    .filter(mask -> pattern.isEmpty() || mask.toLowerCase(Locale.ROOT).contains(pattern))
                    .limit(50).toList();
            context.reply(numeric, bans.isEmpty() ? "No channel bans matched."
                    : "Channel bans for " + channel + ": " + String.join(", ", bans));
            return;
        }
        boolean adding = action.equals("ADD");
        if (!adding && !action.equals("DEL")) {
            context.reply(numeric, "Usage: CHANBAN <#channel> [LIST|ADD|DEL <mask> ...]");
            return;
        }
        if (arguments.length < 2 || arguments.length > 7) {
            context.reply(numeric, "Usage: CHANBAN <#channel> " + action + " <mask ...> (1-6 masks)");
            return;
        }
        List<String> masks = List.of(arguments).subList(1, arguments.length);
        if (masks.stream().anyMatch(mask -> !mask.matches("[^\\s\\p{Cntrl}:]{1,350}"))) {
            context.reply(numeric, "Ban masks must be 1-350 printable characters without spaces or colons.");
            return;
        }
        String modeChange = (adding ? "+" : "-") + "b".repeat(masks.size());
        context.setChannelModes(channel, modeChange, masks);
        context.reply(numeric, masks.size() + " channel ban" + (masks.size() == 1 ? "" : "s")
                + (adding ? " added to " : " removed from ") + channel + ".");
    }

    private void everyoneOut(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null || !snapshot.memberNumerics().contains(context.serviceNumeric())) {
            context.reply(numeric, "HelpServ must be in " + channel + " to clear it.");
            return;
        }
        if (!hasOperatorStatus(snapshot.memberModes().getOrDefault(context.serviceNumeric(), Set.of()))) {
            context.reply(numeric, "HelpServ needs channel operator status to clear " + channel + ".");
            return;
        }
        String selection = "ALL";
        String reason = "clearing channel";
        if (parts.length > 2) {
            String[] options = parts[2].trim().split("\\s+", 2);
            if (options[0].equalsIgnoreCase("ALL") || options[0].equalsIgnoreCase("UNAUTHED")) {
                selection = options[0].toUpperCase(Locale.ROOT);
                if (options.length > 1) {
                    reason = clean(options[1]).trim();
                }
            } else {
                reason = clean(parts[2]).trim();
            }
        }
        if (!snapshot.modes().contains('i')) {
            context.setChannelModes(channel, "+i", List.of());
        }
        int removed = 0;
        for (String member : snapshot.memberNumerics()) {
            if (member.equals(context.serviceNumeric())) {
                continue;
            }
            P10User target = context.networkState().userByNumeric(member).orElse(null);
            if (target == null || level(target).ordinal() >= Level.TRIAL.ordinal()
                    || (selection.equals("UNAUTHED") && !target.accountName().isBlank())) {
                continue;
            }
            context.kickUser(channel, member, reason.isEmpty() ? "clearing channel" : reason);
            removed++;
        }
        context.sendChannelMessage(channel, "Channel cleared; " + removed
                + " regular user" + (removed == 1 ? "" : "s") + " removed and the channel is invite-only.");
        context.reply(numeric, "Removed " + removed + " regular users from " + channel + ".");
    }

    private void dnmo(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: DNMO <#channel> <nick>");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10User target = context.networkState().userByNick(parts[2]).orElse(null);
        LinkedHashMap<String, QueueEntry> queue = waiting.get(channel);
        QueueEntry entry = target == null || queue == null ? null : queue.remove(target.numeric());
        if (entry == null) {
            context.reply(numeric, "That user is not waiting in the queue for " + channel + ".");
            return;
        }
        queue.put(target.numeric(), entry);
        context.reply(target.numeric(), "Please direct support questions to the channel instead of messaging staff.");
        context.reply(numeric, target.nick() + " has been moved to the end of the queue for " + channel + ".");
    }

    private void out(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 2 || parts.length > 3) {
            context.reply(numeric, "Usage: OUT <nick> [duration]");
            return;
        }
        P10User actor = context.networkState().userByNumeric(numeric).orElse(null);
        P10User target = context.networkState().userByNick(parts[1]).orElse(null);
        if (actor == null || target == null || target.numeric().equals(numeric)
                || level(target).ordinal() >= level(actor).ordinal()) {
            context.reply(numeric, "You may only temporarily restrict an online user below your HelpServ level.");
            return;
        }
        long duration = 60 * 60;
        if (parts.length == 3) {
            Long parsed = parseDuration(parts[2]);
            if (parsed == null || parsed > 30 * 24 * 60 * 60L) {
                context.reply(numeric, "Usage: OUT <nick> [duration up to 30d]");
                return;
            }
            duration = parsed;
        }
        long expiresAt = Instant.now().getEpochSecond() + duration;
        temporaryBans.put(temporaryBanKey(target), expiresAt);
        context.reply(target.numeric(), "HelpServ access is temporarily unavailable for "
                + formatDuration(duration) + ".");
        context.reply(numeric, target.nick() + " has been restricted from HelpServ for "
                + formatDuration(duration) + ".");
    }

    private void memberMode(ServiceContext context, String numeric, String command, String[] parts) {
        Level required = command.equals("OP") || command.equals("DEOP") ? Level.STAFF : Level.TRIAL;
        if (!requireLevel(context, numeric, required)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: " + command + " <#channel> <nick>");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before changing member modes.");
            return;
        }
        P10User target = context.networkState().userByNick(parts[2]).orElse(null);
        if (target == null || !isMember(context, channel, target.numeric())) {
            context.reply(numeric, "That user is not currently on " + channel + ".");
            return;
        }
        if (target.numeric().equals(numeric) || level(target).ordinal() >= level(
                context.networkState().userByNumeric(numeric).orElseThrow()).ordinal()) {
            context.reply(numeric, "You cannot change channel modes for that user.");
            return;
        }
        char mode = command.equals("OP") || command.equals("DEOP") ? 'o' : 'v';
        boolean enabled = command.equals("OP") || command.equals("VOICE");
        context.setChannelMemberMode(channel, target.numeric(), mode, enabled);
        context.reply(numeric, (enabled ? "Granted " : "Removed ") + (mode == 'o' ? "operator" : "voice")
                + " status for " + target.nick() + " in " + channel + ".");
    }

    private void channelMessage(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        if (parts.length < 3 || parts[2].isBlank()) {
            context.reply(numeric, "Usage: MESSAGE <#channel> <text>");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!isMember(context, channel, numeric)) {
            context.reply(numeric, "Join " + channel + " before sending channel messages.");
            return;
        }
        if (parts[2].length() > 350) {
            context.reply(numeric, "Channel messages may not exceed 350 characters.");
            return;
        }
        String message = clean(parts[2]).trim();
        if (message.isEmpty()) {
            context.reply(numeric, "Channel messages cannot be empty.");
            return;
        }
        context.sendChannelMessage(channel, message);
        context.reply(numeric, "Message sent to " + channel + ".");
    }

    private void checkChannel(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null) {
            context.reply(numeric, "Channel " + channel + " is not currently on the network.");
            return;
        }
        context.reply(numeric, "Channel " + channel + ": " + snapshot.memberNumerics().size()
                + " members, queue " + (activeQueues.contains(channel) ? "on" : "off") + ".");
        if (!snapshot.topic().isBlank()) {
            context.reply(numeric, "Topic: " + clean(snapshot.topic()));
        }
        for (String member : snapshot.memberNumerics().stream().limit(50).toList()) {
            context.networkState().userByNumeric(member).ifPresent(user ->
                    context.reply(numeric, user.nick() + " (" + level(user).name().toLowerCase(Locale.ROOT) + ")"));
        }
    }

    private String channelSetting(String channel, String setting) {
        return channelSettings.getOrDefault(channel, Map.of()).getOrDefault(setting, "");
    }

    private void setChannelSetting(String channel, String setting, String value) {
        if (store != null) {
            store.setChannelSetting(channel, setting, value);
        }
        channelSettings.computeIfAbsent(channel, ignored -> new LinkedHashMap<>()).put(setting, value);
    }

    private void invite(ServiceContext context, String numeric, String[] parts) {
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        HelpServStore.Ticket ticket = null;
        if (ticketsEnabled(channel) && user == null) {
            context.reply(numeric, "Your network user could not be verified.");
            return;
        }
        if (ticketsEnabled(channel) && level(user).ordinal() < Level.STAFF.ordinal()) {
            if (user.accountName().isBlank()) {
                context.reply(numeric, "You need to be authenticated to use an invite ticket.");
                return;
            }
            ticket = findTicket(channel, user.accountName());
            if (ticket == null) {
                context.reply(numeric, "You do not have a valid invite ticket for " + channel + ".");
                return;
            }
        }
        if (isMember(context, channel, numeric)) {
            context.reply(numeric, "You are already in " + channel + ".");
            return;
        }
        context.inviteUser(channel, numeric);
        if (ticket != null) {
            deleteTicket(channel, user.accountName());
        }
        context.reply(numeric, "You have been invited to " + channel + ".");
    }

    private void issueTicket(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: TICKET <#channel> <nick> [duration] [message]");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!ticketsEnabled(channel)) {
            context.reply(numeric, "Invite tickets are not enabled for " + channel + ".");
            return;
        }
        String[] targetAndDetails = parts[2].split("\\s+", 2);
        P10User target = context.networkState().userByNick(targetAndDetails[0]).orElse(null);
        if (target == null) {
            context.reply(numeric, "That user is not online.");
            return;
        }
        if (target.accountName().isBlank()) {
            context.reply(numeric, "The target user must be authenticated.");
            return;
        }
        Level targetLevel = level(target);
        if (targetLevel.ordinal() < Level.PEON.ordinal()) {
            context.reply(numeric, "That user is not eligible for an invite ticket.");
            return;
        }
        if (targetLevel.ordinal() > Level.FRIEND.ordinal()) {
            context.reply(numeric, "That user does not need an invite ticket.");
            return;
        }
        long lifetime = DEFAULT_TICKET_LIFETIME;
        String message = "";
        if (targetAndDetails.length == 2) {
            String details = targetAndDetails[1].trim();
            int space = details.indexOf(' ');
            String first = space < 0 ? details : details.substring(0, space);
            Long parsedLifetime = parseDuration(first);
            if (parsedLifetime != null) {
                lifetime = parsedLifetime;
                message = space < 0 ? "" : details.substring(space + 1).trim();
            } else if (first.matches("[0-9]+[smhdSMHD]")) {
                context.reply(numeric, "Ticket duration must be between 1 second and 60 days.");
                return;
            } else {
                message = details;
            }
        }
        if (message.length() > 350 || message.chars().anyMatch(Character::isISOControl)) {
            context.reply(numeric, "Ticket messages may not exceed 350 characters or contain control characters.");
            return;
        }
        long expiresAt = Instant.now().getEpochSecond() + lifetime;
        HelpServStore.Ticket ticket = new HelpServStore.Ticket(channel, target.accountName(), expiresAt, message);
        saveTicket(ticket);
        context.reply(numeric, "Issued an invite ticket to " + target.nick() + " for " + channel
                + ", expiring in " + formatDuration(lifetime) + ".");
        context.reply(target.numeric(), "You have been issued an invite ticket for " + channel + ", valid for "
                + formatDuration(lifetime) + ". Use INVITE " + channel + " to join.");
        String ticketMessage = message.isBlank() ? channelSetting(channel, "ticketMessage") : message;
        if (!ticketMessage.isBlank()) {
            context.reply(target.numeric(), "Ticket information for " + channel + ": " + clean(ticketMessage));
        }
    }

    private void listTickets(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!ticketsEnabled(channel)) {
            context.reply(numeric, "Invite tickets are not enabled for " + channel + ".");
            return;
        }
        List<HelpServStore.Ticket> tickets = validTickets(channel);
        if (tickets.isEmpty()) {
            context.reply(numeric, "Channel " + channel + " has no valid invite tickets.");
            return;
        }
        context.reply(numeric, "Valid invite tickets for " + channel + ":");
        tickets.stream().limit(50).forEach(ticket -> context.reply(numeric, ticket.account() + " (expires in "
                + formatDuration(ticket.expiresAt() - Instant.now().getEpochSecond()) + ")"));
    }

    private void showTicket(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: SHOWTICKET <#channel> <account|nick>");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (!ticketsEnabled(channel)) {
            context.reply(numeric, "Invite tickets are not enabled for " + channel + ".");
            return;
        }
        String account = parts[2].startsWith("#") ? parts[2].substring(1) : parts[2];
        P10User user = context.networkState().userByNick(account).orElse(null);
        if (user != null && !user.accountName().isBlank()) {
            account = user.accountName();
        }
        HelpServStore.Ticket ticket = findTicket(channel, account);
        if (ticket == null) {
            context.reply(numeric, "No valid invite ticket found for " + clean(account) + " on " + channel + ".");
            return;
        }
        context.reply(numeric, "Ticket for " + ticket.account() + " on " + channel + " expires in "
                + formatDuration(ticket.expiresAt() - Instant.now().getEpochSecond()) + ".");
        if (!ticket.message().isBlank()) {
            context.reply(numeric, "Ticket message: " + clean(ticket.message()));
        }
    }

    private void resolveTicket(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 3) {
            context.reply(numeric, "Usage: RESOLVE <#channel> <account>");
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        String account = parts[2].trim();
        if (account.startsWith("#")) {
            account = account.substring(1);
        } else {
            P10User onlineUser = context.networkState().userByNick(account).orElse(null);
            if (onlineUser != null && !onlineUser.accountName().isBlank()) {
                account = onlineUser.accountName();
            }
        }
        if (account.isBlank() || account.chars().anyMatch(Character::isWhitespace)
                || account.chars().anyMatch(Character::isISOControl)) {
            context.reply(numeric, "Invalid account name.");
            return;
        }
        if (deleteTicket(channel, account)) {
            context.reply(numeric, "Resolved " + account + "'s invite ticket for " + channel + ".");
        } else {
            context.reply(numeric, "No valid invite ticket for " + account + " on " + channel + ".");
        }
    }

    private void ticketMessage(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length < 3) {
            String current = channelSetting(channel, "ticketMessage");
            context.reply(numeric, "Ticket message for " + channel + ": "
                    + (current.isBlank() ? "(not set)" : clean(current)));
            return;
        }
        if (!parts[2].equalsIgnoreCase("CLEAR") && parts[2].length() > 350) {
            context.reply(numeric, "Ticket messages may not exceed 350 characters.");
            return;
        }
        String message = parts[2].equalsIgnoreCase("CLEAR") ? "" : clean(parts[2]).trim();
        setChannelSetting(channel, "ticketMessage", message);
        context.reply(numeric, message.isBlank() ? "Ticket message cleared for " + channel + "."
                : "Ticket message updated for " + channel + ".");
    }

    private void censor(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length < 3 || parts[2].equalsIgnoreCase("LIST")) {
            listCensors(context, numeric, channel);
            return;
        }
        String[] operation = parts[2].trim().split("\\s+", 2);
        if (operation[0].equalsIgnoreCase("ADD")) {
            if (operation.length < 2) {
                context.reply(numeric, "Usage: CENSOR <#channel> ADD [WARN|KICK|CHANBAN] <pattern> [reason]");
                return;
            }
            addCensor(context, numeric, channel, operation[1]);
        } else if (operation[0].equalsIgnoreCase("DEL")) {
            if (operation.length < 2) {
                context.reply(numeric, "Usage: CENSOR <#channel> DEL <pattern|#index>");
                return;
            }
            deleteCensor(context, numeric, channel, operation[1].trim());
        } else {
            context.reply(numeric, "Usage: CENSOR <#channel> [LIST|ADD [WARN|KICK|CHANBAN] <pattern> [reason]|DEL <pattern|#index>]");
        }
    }

    private void addCensor(ServiceContext context, String numeric, String channel, String arguments) {
        String[] tokens = arguments.trim().split("\\s+", 2);
        String type = "KICK";
        String patternAndReason = arguments.trim();
        if (tokens[0].equalsIgnoreCase("BAN")) {
            context.reply(numeric, "The network-wide BAN censor type is not supported.");
            return;
        }
        if (tokens[0].equalsIgnoreCase("WARN") || tokens[0].equalsIgnoreCase("KICK")
                || tokens[0].equalsIgnoreCase("CHANBAN")) {
            type = tokens[0].toUpperCase(Locale.ROOT);
            if (tokens.length < 2) {
                context.reply(numeric, "A censor pattern is required.");
                return;
            }
            patternAndReason = tokens[1];
        }
        String[] patternParts = patternAndReason.trim().split("\\s+", 2);
        String pattern = patternParts[0];
        String reason = patternParts.length == 2 ? patternParts[1].trim() : "";
        if (pattern.length() > 350 || pattern.chars().anyMatch(Character::isISOControl)) {
            context.reply(numeric, "Censor patterns may not exceed 350 characters or contain control characters.");
            return;
        }
        if (type.equals("WARN") && reason.isBlank()) {
            context.reply(numeric, "WARN censor entries require a reason.");
            return;
        }
        if (reason.length() > 350 || reason.chars().anyMatch(Character::isISOControl)) {
            context.reply(numeric, "Censor reasons may not exceed 350 characters or contain control characters.");
            return;
        }
        CensorRule rule;
        try {
            rule = censorRule(pattern, type, reason);
        } catch (PatternSyntaxException ex) {
            context.reply(numeric, "Invalid censor regular expression: " + clean(ex.getDescription()));
            return;
        }
        LinkedHashMap<String, CensorRule> rules = censorRules.computeIfAbsent(channel,
                ignored -> new LinkedHashMap<>());
        if (rules.containsKey(key(pattern))) {
            context.reply(numeric, "That censor pattern already exists on " + channel + ".");
            return;
        }
        if (store != null) {
            store.addCensor(channel, pattern, type, reason);
        }
        rules.put(key(pattern), rule);
        context.reply(numeric, "Added " + type.toLowerCase(Locale.ROOT) + " censor pattern " + clean(pattern)
                + " on " + channel + ".");
    }

    private void deleteCensor(ServiceContext context, String numeric, String channel, String selector) {
        LinkedHashMap<String, CensorRule> rules = censorRules.getOrDefault(channel, new LinkedHashMap<>());
        CensorRule selected;
        if (selector.matches("#[0-9]+")) {
            try {
                int index = Integer.parseInt(selector.substring(1));
                selected = index < rules.size() ? new ArrayList<>(rules.values()).get(index) : null;
            } catch (NumberFormatException ex) {
                selected = null;
            }
        } else {
            selected = rules.get(key(selector));
        }
        if (selected == null) {
            context.reply(numeric, "Censor pattern not found.");
            return;
        }
        if (store != null) {
            store.deleteCensor(channel, selected.pattern());
        }
        rules.remove(key(selected.pattern()));
        context.reply(numeric, "Censor pattern " + clean(selected.pattern()) + " deleted.");
    }

    private void listCensors(ServiceContext context, String numeric, String channel) {
        LinkedHashMap<String, CensorRule> rules = censorRules.getOrDefault(channel, new LinkedHashMap<>());
        if (rules.isEmpty()) {
            context.reply(numeric, "Nothing is censored on " + channel + ".");
            return;
        }
        context.reply(numeric, "Censored patterns for " + channel + " ("
                + (censorEnabled(channel) ? "active" : "inactive") + "):");
        int index = 0;
        for (CensorRule rule : rules.values()) {
            context.reply(numeric, "#" + index++ + " " + rule.type().toLowerCase(Locale.ROOT) + " "
                    + clean(rule.pattern()) + (rule.reason().isBlank() ? "" : " :: " + clean(rule.reason())));
        }
    }

    private boolean censorMessage(ServiceContext context, P10Event.MessageReceived received) {
        String channel = key(received.target());
        if (!supportChannels.contains(channel) || !censorEnabled(channel)
                || received.sourceNumeric().equals(context.serviceNumeric())) {
            return false;
        }
        P10User sender = context.networkState().userByNumeric(received.sourceNumeric()).orElse(null);
        if (sender == null || !isMember(context, channel, sender.numeric())
                || level(sender).ordinal() >= Level.FRIEND.ordinal()) {
            return false;
        }
        CensorRule match = censorRules.getOrDefault(channel, new LinkedHashMap<>()).values().stream()
                .filter(rule -> rule.compiled().matcher(received.message()).find())
                .findFirst().orElse(null);
        if (match == null) {
            return false;
        }
        String reason = match.reason().isBlank()
                ? (match.type().equals("KICK") ? "Improper user" : "Censor violation")
                : clean(match.reason());
        if (match.type().equals("WARN")) {
            context.reply(sender.numeric(), reason);
            return false;
        }
        if (match.type().equals("CHANBAN")) {
            String mask = "*!" + sender.ident() + "@" + sender.host();
            if (mask.matches("[^\\s\\p{Cntrl}:]{1,350}")) {
                context.setChannelModes(channel, "+b", List.of(mask));
            }
        }
        context.kickUser(channel, sender.numeric(), reason);
        return true;
    }

    private ServiceContext channelCommandContext(
            ServiceContext delegate, String channel, String commandNumeric) {
        boolean canRespondInChannel = isMember(delegate, key(channel), delegate.serviceNumeric());
        return new ServiceContext() {
            @Override
            public String serviceNick() {
                return delegate.serviceNick();
            }

            @Override
            public String serviceNumeric() {
                return delegate.serviceNumeric();
            }

            @Override
            public P10NetworkState networkState() {
                return delegate.networkState();
            }

            @Override
            public void reply(String targetNumeric, String message) {
                if (targetNumeric.equals(commandNumeric) && canRespondInChannel) {
                    delegate.sendChannelMessage(channel, message);
                } else {
                    delegate.reply(targetNumeric, message);
                }
            }

            @Override
            public void sendRaw(String line) {
                delegate.sendRaw(line);
            }

            @Override
            public void kickUser(String targetChannel, String targetNumeric, String reason) {
                delegate.kickUser(targetChannel, targetNumeric, reason);
            }

            @Override
            public void joinChannel(String targetChannel) {
                delegate.joinChannel(targetChannel);
            }

            @Override
            public void setChannelModes(String targetChannel, String modeChange, List<String> arguments) {
                delegate.setChannelModes(targetChannel, modeChange, arguments);
            }

            @Override
            public void setChannelTopic(String targetChannel, String topic) {
                delegate.setChannelTopic(targetChannel, topic);
            }

            @Override
            public void sendChannelMessage(String targetChannel, String message) {
                delegate.sendChannelMessage(targetChannel, message);
            }

            @Override
            public void inviteUser(String targetChannel, String targetNumeric) {
                delegate.inviteUser(targetChannel, targetNumeric);
            }

            @Override
            public void setChannelMemberMode(
                    String targetChannel, String targetNumeric, char mode, boolean enabled) {
                delegate.setChannelMemberMode(targetChannel, targetNumeric, mode, enabled);
            }
        };
    }

    private static CensorRule censorRule(String pattern, String type, String reason) {
        Pattern compiled = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return new CensorRule(pattern, compiled, type.toUpperCase(Locale.ROOT), reason);
    }

    private boolean censorEnabled(String channel) {
        return "on".equals(channelSetting(channel, "censor"));
    }

    private void staffStats(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: STATS <#channel> [#account] [days]");
            return;
        }
        String channel = normalizeChannel(parts[1]);
        if (!supportChannels.contains(channel)) {
            context.reply(numeric, "That is not a configured support channel.");
            return;
        }
        P10User actor = context.networkState().userByNumeric(numeric).orElseThrow();
        if (actor.accountName().isBlank()) {
            context.reply(numeric, "You need an authenticated account to view staff statistics.");
            return;
        }
        String targetAccount = actor.accountName();
        int days = 7;
        if (parts.length == 3 && !parts[2].isBlank()) {
            String[] arguments = parts[2].trim().split("\\s+");
            int argumentIndex = 0;
            if (!arguments[0].matches("[0-9]+")) {
                if (level(actor) != Level.ADMIN || !arguments[0].startsWith("#")
                        || arguments[0].length() < 2) {
                    context.reply(numeric, "Only administrators may view another account's statistics.");
                    return;
                }
                targetAccount = arguments[0].substring(1);
                argumentIndex++;
            }
            if (argumentIndex < arguments.length) {
                Integer parsedDays = parseStatsDays(arguments[argumentIndex]);
                if (parsedDays == null || argumentIndex + 1 != arguments.length) {
                    context.reply(numeric, "Usage: STATS <#channel> [#account] [days 1-30]");
                    return;
                }
                days = parsedDays;
            }
        }
        List<HelpServStore.DailyStats> stats = dailyStats(channel, targetAccount, days);
        if (stats.isEmpty()) {
            context.reply(numeric, "No staff activity is recorded for " + targetAccount + " on " + channel + ".");
            return;
        }
        context.reply(numeric, "Staff activity for " + targetAccount + " on " + channel + " (last "
                + days + " days):");
        stats.forEach(entry -> context.reply(numeric, entry.day() + ": " + entry.lines() + " lines, "
                + entry.words() + " words."));
    }

    private void channelStats(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: CHANSTATS <#channel> [days]");
            return;
        }
        String channel = normalizeChannel(parts[1]);
        if (!supportChannels.contains(channel)) {
            context.reply(numeric, "That is not a configured support channel.");
            return;
        }
        int days = 7;
        if (parts.length == 3) {
            Integer parsedDays = parseStatsDays(parts[2].trim());
            if (parsedDays == null) {
                context.reply(numeric, "Usage: CHANSTATS <#channel> [days 1-30]");
                return;
            }
            days = parsedDays;
        }
        List<HelpServStore.DailyStats> stats = dailyStats(channel, null, days);
        if (stats.isEmpty()) {
            context.reply(numeric, "No channel statistics are recorded for " + channel + ".");
            return;
        }
        context.reply(numeric, "Channel statistics for " + channel + " (last " + days + " days):");
        stats.forEach(entry -> context.reply(numeric, entry.day() + ": " + entry.lines() + " lines, "
                + entry.words() + " words, " + entry.joins() + " joins, " + entry.queueUses()
                + " queue entries, " + entry.staffLines() + " staff lines."));
    }

    private void topStaff(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.STAFF)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: TOP10 <#channel> [days]");
            return;
        }
        String channel = normalizeChannel(parts[1]);
        if (!supportChannels.contains(channel)) {
            context.reply(numeric, "That is not a configured support channel.");
            return;
        }
        int days = 7;
        if (parts.length == 3) {
            Integer parsedDays = parseStatsDays(parts[2].trim());
            if (parsedDays == null) {
                context.reply(numeric, "Usage: TOP10 <#channel> [days 1-30]");
                return;
            }
            days = parsedDays;
        }
        String firstDay = LocalDate.now().minusDays(days - 1L).toString();
        List<HelpServStore.StaffRanking> ranking;
        if (store != null) {
            ranking = store.topStaff(channel, firstDay, MAX_RESULTS);
        } else {
            Map<String, Long> totals = new LinkedHashMap<>();
            memoryStats.forEach((statsKey, stats) -> {
                if (statsKey.channel().equals(channel) && statsKey.day().compareTo(firstDay) >= 0
                        && !statsKey.account().isBlank()) {
                    totals.merge(statsKey.account(), stats.staffLines(), Long::sum);
                }
            });
            ranking = totals.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                    .limit(MAX_RESULTS)
                    .map(entry -> new HelpServStore.StaffRanking(entry.getKey(), entry.getValue()))
                    .toList();
        }
        if (ranking.isEmpty()) {
            context.reply(numeric, "No staff activity is recorded for " + channel + ".");
            return;
        }
        context.reply(numeric, "Most active staff on " + channel + " (last " + days + " days):");
        for (int index = 0; index < ranking.size(); index++) {
            HelpServStore.StaffRanking entry = ranking.get(index);
            context.reply(numeric, (index + 1) + ". " + entry.account() + " - "
                    + entry.staffLines() + " staff lines");
        }
    }

    private void rating(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.TRIAL)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (user == null || user.accountName().isBlank()) {
            context.reply(numeric, "You need an authenticated account to view your activity rating.");
            return;
        }
        int days = 7;
        if (parts.length > 2) {
            Integer parsed = parseStatsDays(parts[2]);
            if (parsed == null) {
                context.reply(numeric, "Usage: RATING <#channel> [days 1-30]");
                return;
            }
            days = parsed;
        }
        List<HelpServStore.DailyStats> stats = dailyStats(channel, user.accountName(), days);
        long lines = stats.stream().mapToLong(HelpServStore.DailyStats::staffLines).sum();
        long words = stats.stream().mapToLong(HelpServStore.DailyStats::words).sum();
        long queueEntries = stats.stream().mapToLong(HelpServStore.DailyStats::queueUses).sum();
        context.reply(numeric, "Your HelpServ activity for " + channel + " over the last " + days
                + " days: " + lines + " staff lines, " + words + " words and " + queueEntries
                + " queue entries.");
    }

    private void activeStaff(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.ADMIN)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null) {
            context.reply(numeric, "Channel " + channel + " is not currently on the network.");
            return;
        }
        List<P10User> staff = snapshot.memberNumerics().stream()
                .map(member -> context.networkState().userByNumeric(member).orElse(null))
                .filter(java.util.Objects::nonNull)
                .filter(user -> !user.numeric().equals(context.serviceNumeric())
                        && level(user).ordinal() >= Level.TRIAL.ordinal())
                .sorted(java.util.Comparator.comparing(P10User::nick, String.CASE_INSENSITIVE_ORDER))
                .toList();
        context.reply(numeric, "Active staff in " + channel + ": "
                + (staff.isEmpty() ? "(none)" : String.join(", ", staff.stream()
                        .map(user -> user.nick() + " (" + level(user).name().toLowerCase(Locale.ROOT) + ")")
                        .toList())));
    }

    private void report(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.OPER)) {
            return;
        }
        if (parts.length < 2) {
            context.reply(numeric, "Usage: REPORT <#source> [#destination|OFF]");
            return;
        }
        String source = normalizeChannel(parts[1]);
        if (!supportChannels.contains(source)) {
            context.reply(numeric, "That is not a configured support source channel.");
            return;
        }
        if (parts.length < 3) {
            String destination = channelSetting(source, "reportTo");
            context.reply(numeric, destination.isBlank()
                    ? source + " has no periodic report destination."
                    : source + " reports activity to " + destination + " every 5 minutes.");
            return;
        }
        String destination = parts[2];
        if (destination.equalsIgnoreCase("OFF")) {
            setChannelSetting(source, "reportTo", "");
            context.reply(numeric, "Periodic reports disabled for " + source + ".");
            return;
        }
        destination = normalizeChannel(destination);
        if (!supportChannels.contains(destination)) {
            context.reply(numeric, "The report destination must be a HelpServ-managed support channel.");
            return;
        }
        if (!isMember(context, destination, context.serviceNumeric())) {
            context.reply(numeric, "HelpServ must be in " + destination + " before it can receive reports.");
            return;
        }
        setChannelSetting(source, "reportTo", destination);
        reportWindows.computeIfAbsent(source, ignored -> new ReportWindow()).clear();
        context.reply(numeric, source + " will report activity to " + destination + " every 5 minutes.");
    }

    private void idleKick(ServiceContext context, String numeric, String[] parts) {
        if (!requireLevel(context, numeric, Level.OPER)) {
            return;
        }
        String channel = requestedChannel(context, numeric, parts);
        if (channel == null) {
            return;
        }
        if (parts.length < 3) {
            long seconds = idleKickSeconds(channel);
            context.reply(numeric, "Idle kick for " + channel + " is "
                    + (seconds == 0 ? "off." : "set to " + formatDuration(seconds) + "."));
            return;
        }
        if (parts[2].equalsIgnoreCase("OFF")) {
            setChannelSetting(channel, "idleKick", "");
            context.reply(numeric, "Idle kick disabled for " + channel + ".");
            return;
        }
        Long seconds = parseDuration(parts[2]);
        if (seconds == null || seconds < 60 || seconds > 30 * 24 * 60 * 60L) {
            context.reply(numeric, "Usage: IDLEKICK <#channel> [duration 1m-30d|OFF]");
            return;
        }
        P10Channel snapshot = context.networkState().channel(channel).orElse(null);
        if (snapshot == null || !hasOperatorStatus(
                snapshot.memberModes().getOrDefault(context.serviceNumeric(), Set.of()))) {
            context.reply(numeric, "HelpServ needs channel operator status to enforce idle kicks in " + channel + ".");
            return;
        }
        setChannelSetting(channel, "idleKick", Long.toString(seconds));
        context.reply(numeric, "Idle kick for regular users on " + channel + " set to "
                + formatDuration(seconds) + ".");
    }

    private long idleKickSeconds(String channel) {
        String value = channelSetting(channel, "idleKick");
        if (value.isBlank()) {
            return 0;
        }
        try {
            long seconds = Long.parseLong(value);
            if (seconds < 60 || seconds > 30 * 24 * 60 * 60L) {
                throw new IllegalStateException("Invalid stored HelpServ idle-kick value for " + channel);
            }
            return seconds;
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("Invalid stored HelpServ idle-kick value for " + channel, ex);
        }
    }

    private void enforceIdleKick(ServiceContext context, String channel, P10Channel snapshot, long now) {
        long idleLimit = idleKickSeconds(channel);
        if (idleLimit == 0) {
            return;
        }
        if (!hasOperatorStatus(snapshot.memberModes().getOrDefault(context.serviceNumeric(), Set.of()))) {
            return;
        }
        for (String numeric : snapshot.memberNumerics()) {
            if (numeric.equals(context.serviceNumeric())) {
                continue;
            }
            P10User user = context.networkState().userByNumeric(numeric).orElse(null);
            if (user == null || level(user).ordinal() >= Level.TRIAL.ordinal()) {
                continue;
            }
            long lastSeen = lastActivity.computeIfAbsent(new ActivityKey(channel, numeric), ignored -> now);
            if (now - lastSeen >= idleLimit) {
                context.kickUser(channel, numeric, "Idle too long");
                lastActivity.remove(new ActivityKey(channel, numeric));
            }
        }
    }

    private void sendReports(ServiceContext context) {
        for (String source : supportChannels) {
            String destination = channelSetting(source, "reportTo");
            if (destination.isBlank()) {
                continue;
            }
            if (!supportChannels.contains(destination)) {
                throw new IllegalStateException("Invalid stored HelpServ report destination for " + source);
            }
            if (!isMember(context, destination, context.serviceNumeric())) {
                continue;
            }
            ReportWindow window = reportWindows.computeIfAbsent(source, ignored -> new ReportWindow());
            context.sendChannelMessage(destination, "Activity report for " + source + " (last 5 minutes): "
                    + window.lines + " lines, " + window.words + " words, " + window.joins
                    + " joins and " + window.queueUses + " queue entries (" + window.staffLines
                    + " staff lines).");
            window.clear();
        }
    }

    private List<HelpServStore.DailyStats> dailyStats(String channel, String account, int days) {
        String firstDay = LocalDate.now().minusDays(days - 1L).toString();
        if (store != null) {
            return store.stats(channel, account, firstDay);
        }
        Map<String, long[]> totalsByDay = new TreeMap<>(Collections.reverseOrder());
        memoryStats.forEach((statsKey, stats) -> {
            if (statsKey.channel().equals(channel) && statsKey.day().compareTo(firstDay) >= 0
                    && (account == null || statsKey.account().equals(key(account)))) {
                long[] totals = totalsByDay.computeIfAbsent(statsKey.day(), ignored -> new long[5]);
                totals[0] += stats.lines();
                totals[1] += stats.words();
                totals[2] += stats.joins();
                totals[3] += stats.queueUses();
                totals[4] += stats.staffLines();
            }
        });
        return totalsByDay.entrySet().stream().map(entry -> {
            long[] totals = entry.getValue();
            return new HelpServStore.DailyStats(
                    entry.getKey(), totals[0], totals[1], totals[2], totals[3], totals[4]);
        }).toList();
    }

    private void recordMessageStats(ServiceContext context, P10Event.MessageReceived received) {
        String channel = key(received.target());
        if (!received.target().startsWith("#") || !supportChannels.contains(channel)
                || received.sourceNumeric().equals(context.serviceNumeric())
                || !isMember(context, channel, received.sourceNumeric())) {
            return;
        }
        P10User user = context.networkState().userByNumeric(received.sourceNumeric()).orElse(null);
        if (user == null) {
            return;
        }
        long words = java.util.Arrays.stream(received.message().trim().split("\\s+"))
                .filter(word -> !word.isEmpty()).count();
        long staffLine = level(user).ordinal() > Level.PEON.ordinal() ? 1 : 0;
        ReportWindow window = reportWindows.computeIfAbsent(channel, ignored -> new ReportWindow());
        window.lines++;
        window.words += words;
        window.staffLines += staffLine;
        if (!statsEnabled(channel)) {
            return;
        }
        recordStats(channel, user.accountName(), 1, words, 0, 0, staffLine);
    }

    private void recordStats(
            String channel, String account, long lines, long words, long joins, long queueUses, long staffLines) {
        if (!statsEnabled(channel)) {
            return;
        }
        String day = LocalDate.now().toString();
        String normalizedAccount = account == null ? "" : account;
        if (store != null) {
            store.addStats(channel, day, normalizedAccount, lines, words, joins, queueUses, staffLines);
            return;
        }
        StatsKey statsKey = new StatsKey(key(channel), day, key(normalizedAccount));
        HelpServStore.DailyStats previous = memoryStats.getOrDefault(
                statsKey, new HelpServStore.DailyStats(day, 0, 0, 0, 0, 0));
        memoryStats.put(statsKey, new HelpServStore.DailyStats(day, previous.lines() + lines,
                previous.words() + words, previous.joins() + joins, previous.queueUses() + queueUses,
                previous.staffLines() + staffLines));
    }

    private static Integer parseStatsDays(String value) {
        try {
            int days = Integer.parseInt(value);
            return days >= 1 && days <= 30 ? days : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private boolean statsEnabled(String channel) {
        return "on".equals(channelSetting(channel, "stats"));
    }

    private boolean channelCommandsEnabled(String channel) {
        return supportChannels.contains(channel) && !"off".equals(channelSetting(channel, "commands"));
    }

    private HelpServStore.Ticket findTicket(String channel, String account) {
        long now = Instant.now().getEpochSecond();
        if (store != null) {
            return store.ticket(channel, account, now);
        }
        HelpServStore.Ticket ticket = memoryTickets.get(ticketKey(channel, account));
        return ticket != null && ticket.expiresAt() > now ? ticket : null;
    }

    private List<HelpServStore.Ticket> validTickets(String channel) {
        long now = Instant.now().getEpochSecond();
        if (store != null) {
            return store.tickets(channel, now);
        }
        return memoryTickets.values().stream()
                .filter(ticket -> ticket.channel().equals(channel) && ticket.expiresAt() > now)
                .toList();
    }

    private void saveTicket(HelpServStore.Ticket ticket) {
        if (store != null) {
            store.setTicket(ticket.channel(), ticket.account(), ticket.expiresAt(), ticket.message());
        } else {
            memoryTickets.put(ticketKey(ticket.channel(), ticket.account()), ticket);
        }
    }

    private boolean deleteTicket(String channel, String account) {
        if (store != null) {
            return store.deleteTicket(channel, account);
        }
        return memoryTickets.remove(ticketKey(channel, account)) != null;
    }

    private boolean ticketsEnabled(String channel) {
        return "on".equals(channelSetting(channel, "tickets"));
    }

    private static String ticketKey(String channel, String account) {
        return channel + "\u0000" + key(account);
    }

    private static Long parseDuration(String value) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("([1-9][0-9]*)([smhd])",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(value);
        if (!matcher.matches()) {
            return null;
        }
        long multiplier = switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
            case "s" -> 1;
            case "m" -> 60;
            case "h" -> 60 * 60;
            case "d" -> 24 * 60 * 60;
            default -> throw new IllegalStateException("Unexpected duration unit");
        };
        try {
            long seconds = Math.multiplyExact(Long.parseLong(matcher.group(1)), multiplier);
            return seconds <= MAX_TICKET_LIFETIME ? seconds : null;
        } catch (ArithmeticException | NumberFormatException ex) {
            return null;
        }
    }

    private static String formatDuration(long seconds) {
        long days = seconds / (24 * 60 * 60);
        if (days > 0) {
            return days + "d";
        }
        long hours = seconds / (60 * 60);
        if (hours > 0) {
            return hours + "h";
        }
        long minutes = seconds / 60;
        return minutes > 0 ? minutes + "m" : Math.max(1, seconds) + "s";
    }

    private String requestedChannel(ServiceContext context, String numeric, String[] parts) {
        if (parts.length < 2) {
            context.reply(numeric, "Usage: " + parts[0].toUpperCase(Locale.ROOT) + " <#channel>");
            return null;
        }
        String channel = normalizeChannel(parts[1]);
        if (!supportChannels.contains(channel)) {
            context.reply(numeric, "That is not a configured support channel.");
            return null;
        }
        return channel;
    }

    private void addToQueue(ServiceContext context, String channel, P10User user) {
        if (!isQueueUser(user) || beingHelped.getOrDefault(channel, new LinkedHashMap<>())
                .containsKey(user.numeric())) {
            return;
        }
        LinkedHashMap<String, QueueEntry> queue = waiting.computeIfAbsent(channel, ignored -> new LinkedHashMap<>());
        if (queue.containsKey(user.numeric())) {
            context.reply(user.numeric(), "You are already in the queue for " + channel + ".");
            return;
        }
        queue.put(user.numeric(), new QueueEntry(user.numeric(), user.nick(), Instant.now().getEpochSecond()));
        recordStats(channel, user.accountName(), 0, 0, 0, 1, 0);
        reportWindows.computeIfAbsent(channel, ignored -> new ReportWindow()).queueUses++;
        context.reply(user.numeric(), "You have joined the support queue for " + channel
                + " at position " + queue.size() + ".");
        context.sendChannelMessage(channel, user.nick() + " has joined the support queue.");
        maintainQueue(context, channel);
    }

    private boolean removeFromQueue(String channel, String numeric) {
        boolean removed = waiting.getOrDefault(channel, new LinkedHashMap<>()).remove(numeric) != null;
        removed |= beingHelped.getOrDefault(channel, new LinkedHashMap<>()).remove(numeric) != null;
        return removed;
    }

    private void replaceQueuedNick(P10User user) {
        for (String channel : supportChannels) {
            replaceNick(waiting.get(channel), user);
            replaceNick(beingHelped.get(channel), user);
        }
    }

    private static void replaceNick(Map<String, QueueEntry> entries, P10User user) {
        if (entries == null) {
            return;
        }
        QueueEntry existing = entries.get(user.numeric());
        if (existing != null) {
            entries.put(user.numeric(), new QueueEntry(user.numeric(), user.nick(), existing.queuedAt()));
        }
    }

    private boolean requireLevel(ServiceContext context, String numeric, Level required) {
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        if (user == null || level(user).ordinal() < required.ordinal()) {
            context.reply(numeric, "Sorry, this command is not available to you.");
            return false;
        }
        return true;
    }

    private Level level(P10User user) {
        if (temporaryBans.getOrDefault(temporaryBanKey(user), 0L) > Instant.now().getEpochSecond()) {
            return Level.IMPROPER;
        }
        if (!user.accountName().isBlank() && chanServStore != null
                && chanServStore.accountExists(user.accountName())) {
            long flags = chanServStore.accountFlags(user.accountName());
            Level chanServLevel = Level.USER;
            if ((flags & (ChanServStore.USER_FLAG_ADMIN | ChanServStore.USER_FLAG_DEV)) != 0) {
                chanServLevel = Level.ADMIN;
            } else if ((flags & ChanServStore.USER_FLAG_OPER) != 0) {
                chanServLevel = Level.OPER;
            } else if ((flags & ChanServStore.USER_FLAG_STAFF) != 0) {
                chanServLevel = Level.STAFF;
            } else if ((flags & ChanServStore.USER_FLAG_HELPER) != 0) {
                chanServLevel = Level.TRIAL;
            }
            return user.modes().contains('o') && chanServLevel.ordinal() < Level.OPER.ordinal()
                    ? Level.OPER : chanServLevel;
        }
        Level configured = user.accountName().isBlank()
                ? Level.USER : staffLevels.getOrDefault(key(user.accountName()), Level.USER);
        if (user.modes().contains('o') && configured.ordinal() < Level.OPER.ordinal()) {
            return Level.OPER;
        }
        return configured;
    }

    private boolean isQueueUser(P10User user) {
        Level level = level(user);
        return level == Level.USER || level == Level.PEON;
    }

    private static Set<String> channels(String value) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String raw : value.split(",")) {
            if (raw.isBlank()) {
                continue;
            }
            String channel = normalizeChannel(raw);
            if (!channel.matches("#[A-Za-z0-9_\\-\\[\\]{}|`^]{1,63}")) {
                throw new IllegalArgumentException("Invalid HelpServ support channel: " + raw);
            }
            if (isForbiddenChannel(channel)) {
                throw new IllegalArgumentException(channel + " is reserved and cannot be a HelpServ channel");
            }
            result.add(channel);
        }
        return Collections.unmodifiableSet(result);
    }

    private static boolean isForbiddenChannel(String channel) {
        return key(channel).equals("#twilightzone");
    }

    private static Map<String, Level> staffLevels(Map<String, String> options) {
        Map<String, Level> result = new LinkedHashMap<>();
        options.forEach((key, value) -> {
            if (!key.startsWith("staffAccount.")) {
                return;
            }
            String account = key.substring("staffAccount.".length());
            if (account.isBlank() || account.chars().anyMatch(Character::isWhitespace)
                    || account.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Invalid HelpServ staff account name");
            }
            try {
                result.put(key(account), Level.valueOf(value.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "HelpServ staffAccount roles must be IMPROPER, PEON, FRIEND, TRIAL, STAFF, OPER or ADMIN",
                        ex);
            }
        });
        return Map.copyOf(result);
    }

    private static String normalizeChannel(String channel) {
        return channel.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isMember(ServiceContext context, String channel, String numeric) {
        return context.networkState().channel(channel)
                .map(snapshot -> snapshot.memberNumerics().contains(numeric)).orElse(false);
    }

    private static boolean hasOperatorStatus(Set<Character> modes) {
        return modes.contains('o') || modes.contains('q') || modes.contains('a')
                || modes.contains('y') || modes.contains('h');
    }

    private String findTopic(String requested) {
        return topics.keySet().stream()
                .filter(name -> name.equalsIgnoreCase(requested))
                .findFirst().orElse(null);
    }

    private void showText(ServiceContext context, String numeric, String content) {
        for (String line : content.split("\\R")) {
            if (!line.isBlank()) {
                context.reply(numeric, clean(line));
            }
        }
    }

    private static String clean(String value) {
        String cleaned = value.replaceAll("\\p{Cntrl}", " ");
        return cleaned.substring(0, Math.min(350, cleaned.length()));
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static HelpCommand command(String name, String syntax, String description, Level requiredLevel) {
        return new HelpCommand(new ServiceCommandHelp.Command(name, syntax, description), requiredLevel);
    }

    private static HelpCommand findCommand(String name) {
        return COMMANDS.stream().filter(command -> command.details().name().equalsIgnoreCase(name))
                .findFirst().orElse(null);
    }
}
