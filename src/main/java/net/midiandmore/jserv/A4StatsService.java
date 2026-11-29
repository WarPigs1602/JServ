package net.midiandmore.jserv;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class A4StatsService implements P10Service {
    private static final long CHANNEL_SYNC_SECONDS = 30;
    private static final long RELATION_WINDOW_SECONDS = 120;
    private static final int RELATION_WINDOW_MESSAGES = 10;
    private static final int MAX_TOP = 20;
    private static final java.util.Set<String> OPERATOR_COMMANDS = java.util.Set.of("ADDCHAN", "DELCHAN", "PRIVACY");
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("ADDCHAN", "ADDCHAN <#channel> [privacy]",
                    "Enable channel statistics; privacy is 0 public, 1 channel presence, or 2 authenticated accounts."),
            new ServiceCommandHelp.Command("DELCHAN", "DELCHAN <#channel>", "Disable channel statistics."),
            new ServiceCommandHelp.Command("FINDUSER", "FINDUSER <#channel> <pattern>",
                    "Find active or authenticated users in a channel's statistics."),
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("HOURS", "HOURS <#channel> [account|nick]",
                    "Show message counts by UTC hour for a channel or user."),
            new ServiceCommandHelp.Command("KICKS", "KICKS <#channel>", "Show recent channel kicks."),
            new ServiceCommandHelp.Command("PRIVACY", "PRIVACY <#channel> <0|1|2>", "Change channel statistics privacy."),
            new ServiceCommandHelp.Command("RELATIONS", "RELATIONS <#channel> [account|nick]",
                    "Show users who have recently talked in the same channel."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("STATS", "STATS <#channel> [account|nick]",
                    "Show channel totals or statistics for one account or nickname."),
            new ServiceCommandHelp.Command("TOP", "TOP <#channel> [limit]", "Show the most active users."),
            new ServiceCommandHelp.Command("TOPICS", "TOPICS <#channel>", "Show recent channel topics."));

    private final A4StatsStore store;
    private final String channelServiceNick;
    private final List<String> foulWords;
    private final Map<String, ArrayDeque<RecentSpeaker>> recentSpeakers = new HashMap<>();
    private final Map<String, MessageRun> messageRuns = new HashMap<>();
    private long nextChannelSync;

    private record RecentSpeaker(P10User user, long timestamp) {
    }

    private record MessageRun(P10User user, int count) {
    }

    A4StatsService(Database database, Map<String, String> options) {
        store = new A4StatsStore(database);
        channelServiceNick = options.getOrDefault("channelServiceNick", "ChanServ");
        if (channelServiceNick.isBlank() || channelServiceNick.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("A4Stats channelServiceNick must be a non-empty nick");
        }
        foulWords = options.getOrDefault("foulWords", "").isBlank()
                ? List.of()
                : java.util.Arrays.stream(options.get("foulWords").split(","))
                        .map(String::trim)
                        .filter(word -> !word.isEmpty())
                        .map(word -> word.toLowerCase(Locale.ROOT))
                        .limit(100)
                        .toList();
    }

    @Override
    public synchronized void onMessage(
            ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        P10User requester = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        if (requester == null) {
            return;
        }
        String[] parts = message.trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) {
            context.reply(sourceNumeric, "Use HELP to list available commands.");
            return;
        }
        List<ServiceCommandHelp.Command> available = availableCommands(requester);
        switch (parts[0].toUpperCase(Locale.ROOT)) {
            case "HELP" -> {
                if (parts.length == 2) {
                    ServiceCommandHelp.help(context, sourceNumeric, "A4Stats", available, parts[1]);
                } else {
                    ServiceCommandHelp.showCommands(context, sourceNumeric, "A4Stats", available);
                }
            }
            case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(
                    context, sourceNumeric, "A4Stats", available);
            case "HOURS" -> showHours(context, requester, parts);
            case "ADDCHAN" -> addChannel(context, requester, parts);
            case "DELCHAN" -> deleteChannel(context, requester, parts);
            case "FINDUSER" -> findUsers(context, requester, parts);
            case "PRIVACY" -> setPrivacy(context, requester, parts);
            case "RELATIONS" -> showRelations(context, requester, parts);
            case "STATS" -> showStats(context, requester, parts);
            case "TOP" -> showTop(context, requester, parts);
            case "TOPICS" -> showTopics(context, requester, parts);
            case "KICKS" -> showKicks(context, requester, parts);
            default -> context.reply(sourceNumeric, "Unknown command. Try HELP.");
        }
    }

    private static List<ServiceCommandHelp.Command> availableCommands(P10User requester) {
        if (isOperator(requester)) {
            return COMMANDS;
        }
        return COMMANDS.stream()
                .filter(command -> !OPERATOR_COMMANDS.contains(command.name()))
                .toList();
    }

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.MessageReceived received && !received.notice()) {
            recordMessage(context, received);
        } else if (event instanceof P10Event.ChannelTopicChanged changed) {
            P10User setter = context.networkState().userByNumeric(changed.sourceNumeric()).orElse(null);
            if (setter != null && isMonitored(context, changed.channel().name())) {
                store.recordTopic(changed.channel().name(), setter, now(), changed.channel().topic());
            }
        } else if (event instanceof P10Event.UserKicked kicked) {
            P10User kicker = context.networkState().userByNumeric(kicked.kickerNumeric()).orElse(null);
            if (kicker != null && isMonitored(context, kicked.channel().name())) {
                store.recordKick(kicked.channel().name(), kicker, kicked.user(), now(), kicked.reason());
            }
        } else if (event instanceof P10Event.ChannelModesChanged changed) {
            recordOperatorModes(context, changed);
        } else if (event instanceof P10Event.UserJoined joined) {
            recordActivity(context, joined.channel().name(), joined.user(), now(), "JOIN");
        } else if (event instanceof P10Event.UserParted parted) {
            recordActivity(context, parted.channel().name(), parted.user(), now(), "PART " + parted.reason());
        } else if (event instanceof P10Event.UserRemoved removed) {
            for (P10Channel channel : removed.channels()) {
                recordActivity(context, channel.name(), removed.user(), now(), "QUIT");
            }
        } else if (event instanceof P10Event.NickChanged changed) {
            for (P10Channel channel : context.networkState().channels()) {
                if (channel.memberNumerics().contains(changed.current().numeric())
                        && isMonitored(context, channel.name())) {
                    recordActivity(context, channel.name(), changed.current(), now(),
                            "NICK " + changed.previous().nick() + " -> " + changed.current().nick());
                }
            }
        }
    }

    @Override
    public synchronized void onTimer(ServiceContext context) {
        long now = now();
        if (now < nextChannelSync) {
            return;
        }
        nextChannelSync = now + CHANNEL_SYNC_SECONDS;
        syncChannels(context);
    }

    private void addChannel(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length < 2 || parts.length > 3 || !validChannel(parts[1])) {
            reply(context, requester, "Usage: ADDCHAN <#channel> [privacy 0|1|2]");
            return;
        }
        if (!isOperator(requester)) {
            reply(context, requester, "This command is only available to IRC operators.");
            return;
        }
        int privacy = parts.length > 2 ? parsePrivacy(parts[2]) : 1;
        if (privacy < 0) {
            reply(context, requester, "Privacy must be 0, 1 or 2.");
            return;
        }
        store.enableChannel(parts[1], privacy);
        syncChannels(context);
        reply(context, requester, "Statistics enabled for " + parts[1] + " (privacy " + privacy + ").");
    }

    private void deleteChannel(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length != 2 || !validChannel(parts[1])) {
            reply(context, requester, "Usage: DELCHAN <#channel>");
            return;
        }
        if (!isOperator(requester)) {
            reply(context, requester, "This command is only available to IRC operators.");
            return;
        }
        if (store.channel(parts[1]).isEmpty()) {
            reply(context, requester, "Statistics are not enabled for that channel.");
            return;
        }
        store.disableChannel(parts[1]);
        context.networkState().channel(parts[1])
                .filter(channel -> channel.memberNumerics().contains(context.serviceNumeric()))
                .ifPresent(channel -> context.partChannel(channel.name(), "A4Stats monitoring disabled"));
        reply(context, requester, "Statistics disabled for " + parts[1] + "; stored history was retained.");
    }

    private void setPrivacy(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length != 3 || !validChannel(parts[1])) {
            reply(context, requester, "Usage: PRIVACY <#channel> <0|1|2>");
            return;
        }
        if (!isOperator(requester)) {
            reply(context, requester, "This command is only available to IRC operators.");
            return;
        }
        int privacy = parsePrivacy(parts[2]);
        if (privacy < 0) {
            reply(context, requester, "Privacy must be 0, 1 or 2.");
            return;
        }
        if (store.channel(parts[1]).isEmpty()) {
            reply(context, requester, "Statistics are not enabled for that channel.");
            return;
        }
        store.setPrivacy(parts[1], privacy);
        reply(context, requester, "Privacy for " + parts[1] + " is now " + privacy + ".");
    }

    private void showStats(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length > 3) {
            reply(context, requester, "Usage: STATS <#channel> [account|nick]");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(context, requester, parts, "STATS <#channel> [account|nick]");
        if (channel == null) {
            return;
        }
        if (parts.length > 2) {
            A4StatsStore.UserStats user = store.user(channel.name(), parts[2]).orElse(null);
            if (user == null) {
                reply(context, requester, "No statistics found for " + clean(parts[2]) + " in " + channel.name() + ".");
                return;
            }
            reply(context, requester, channel.name() + " stats for "
                    + (user.account().isBlank() ? user.nick() : user.account()) + ": "
                    + user.lines() + " lines, " + user.words() + " words, "
                    + user.chars() + " characters, " + user.actions() + " actions, "
                    + user.happy() + " happy, " + user.sad() + " sad, "
                    + user.questions() + " questions, " + user.yelling() + " exclamations, "
                    + user.caps() + " caps, " + user.highlights() + " highlights, "
                    + user.slaps() + " slaps, " + user.slapped() + " times slapped, "
                    + user.ops() + " ops, " + user.deops() + " deops, "
                    + user.foul() + " configured-word matches, " + user.rating() + " activity points, "
                    + user.monologues() + " consecutive-message streaks.");
            if (!user.lastMessage().isBlank()) {
                reply(context, requester, "Last activity: " + user.lastMessage());
            }
            if (!user.quote().isBlank()) {
                reply(context, requester, "Quote: " + user.quote());
            }
            return;
        }
        A4StatsStore.Totals totals = store.totals(channel.name());
        reply(context, requester, channel.name() + ": " + totals.users() + " users, "
                + totals.lines() + " lines, " + totals.words() + " words, "
                + totals.chars() + " characters, " + totals.actions() + " actions, "
                + totals.happy() + " happy, " + totals.sad() + " sad, "
                + totals.questions() + " questions, " + totals.yelling() + " exclamations, "
                + totals.caps() + " caps, " + totals.highlights() + " highlights, "
                + totals.foul() + " configured-word matches.");
        reply(context, requester, totals.slaps() + " slaps, " + totals.slapped()
                + " times slapped, " + totals.ops() + " ops, " + totals.deops() + " deops.");
        reply(context, requester, totals.monologues() + " consecutive-message streaks.");
        reply(context, requester, "Kicks: " + totals.kicks() + " given, " + totals.kicked() + " received.");
        showTopRows(context, requester, channel.name(), 5);
    }

    private void showTop(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length > 3) {
            reply(context, requester, "Usage: TOP <#channel> [limit]");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(context, requester, parts, "TOP <#channel> [limit]");
        if (channel == null) {
            return;
        }
        int limit = parts.length > 2 ? parseBounded(parts[2], 1, MAX_TOP) : 10;
        if (limit < 1) {
            reply(context, requester, "Limit must be between 1 and " + MAX_TOP + ".");
            return;
        }
        showTopRows(context, requester, channel.name(), limit);
    }

    private void findUsers(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length > 3) {
            reply(context, requester, "Usage: FINDUSER <#channel> <pattern>");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(
                context, requester, parts, "FINDUSER <#channel> <pattern>");
        if (channel == null) {
            return;
        }
        if (parts.length < 3 || parts[2].isBlank()) {
            reply(context, requester, "Usage: FINDUSER <#channel> <pattern>");
            return;
        }
        String pattern = sqlPattern(parts[2]);
        List<A4StatsStore.UserMatch> users = store.findUsers(channel.name(), pattern, 20);
        if (users.isEmpty()) {
            reply(context, requester, "No matching users found in " + channel.name() + ".");
            return;
        }
        reply(context, requester, "Matching users in " + channel.name() + ":");
        for (A4StatsStore.UserMatch user : users) {
            String label = user.account().isBlank() ? user.nick() : user.account();
            reply(context, requester, clean(label) + " (nick " + clean(user.nick())
                    + ", " + user.lines() + " lines)");
        }
    }

    private void showTopRows(ServiceContext context, P10User requester, String channel, int limit) {
        List<A4StatsStore.UserStats> users = store.topUsers(channel, limit);
        if (users.isEmpty()) {
            reply(context, requester, "No statistics recorded for " + channel + " yet.");
            return;
        }
        reply(context, requester, "Most active users in " + channel + ":");
        int rank = 1;
        for (A4StatsStore.UserStats user : users) {
            String label = user.account().isBlank() ? user.nick() : user.account();
            reply(context, requester, rank++ + ". " + clean(label) + " - "
                    + user.lines() + " lines, " + user.words() + " words");
        }
    }

    private void showTopics(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length != 2) {
            reply(context, requester, "Usage: TOPICS <#channel>");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(context, requester, parts, "TOPICS <#channel>");
        if (channel == null) {
            return;
        }
        List<A4StatsStore.Topic> topics = store.topics(channel.name(), 10);
        if (topics.isEmpty()) {
            reply(context, requester, "No topic history for " + channel.name() + ".");
            return;
        }
        for (A4StatsStore.Topic topic : topics) {
            reply(context, requester, topic.timestamp() + " " + clean(topic.setBy()) + ": "
                    + clean(topic.topic()));
        }
    }

    private void showRelations(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length > 3) {
            reply(context, requester, "Usage: RELATIONS <#channel> [account|nick]");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(
                context, requester, parts, "RELATIONS <#channel> [account|nick]");
        if (channel == null) {
            return;
        }
        String selector = parts.length > 2 ? parts[2] : null;
        List<A4StatsStore.Relation> relations = store.relations(channel.name(), selector, 10);
        if (relations.isEmpty()) {
            reply(context, requester, selector == null
                    ? "No relationships recorded for " + channel.name() + "."
                    : "No relationships found for " + clean(selector) + " in " + channel.name() + ".");
            return;
        }
        reply(context, requester, (selector == null ? "Most frequent conversation partners in "
                : "Conversation partners for " + clean(selector) + " in ") + channel.name() + ":");
        for (A4StatsStore.Relation relation : relations) {
            reply(context, requester, clean(relation.first()) + " and " + clean(relation.second())
                    + " (" + relation.score() + " recent co-occurrences)");
        }
    }

    private void showHours(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length < 2 || parts.length > 3) {
            reply(context, requester, "Usage: HOURS <#channel> [account|nick]");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(
                context, requester, parts, "HOURS <#channel> [account|nick]");
        if (channel == null) {
            return;
        }
        List<Long> totals;
        if (parts.length == 3) {
            A4StatsStore.UserStats user = store.user(channel.name(), parts[2]).orElse(null);
            if (user == null) {
                reply(context, requester, "No statistics found for " + clean(parts[2])
                        + " in " + channel.name() + ".");
                return;
            }
            totals = store.hourlyUserTotals(channel.name(), parts[2]);
            reply(context, requester, "Message counts by UTC hour for "
                    + (user.account().isBlank() ? user.nick() : user.account()) + " in " + channel.name() + ":");
        } else {
            totals = store.hourlyTotals(channel.name());
            reply(context, requester, "Message counts by UTC hour for " + channel.name() + ":");
        }
        for (int start = 0; start < totals.size(); start += 6) {
            StringBuilder line = new StringBuilder();
            for (int hour = start; hour < start + 6; hour++) {
                if (!line.isEmpty()) {
                    line.append(' ');
                }
                line.append(String.format(Locale.ROOT, "%02d", hour)).append(':').append(totals.get(hour));
            }
            reply(context, requester, line.toString());
        }
    }

    private void showKicks(ServiceContext context, P10User requester, String[] parts) {
        if (parts.length != 2) {
            reply(context, requester, "Usage: KICKS <#channel>");
            return;
        }
        A4StatsStore.Channel channel = readableChannel(context, requester, parts, "KICKS <#channel>");
        if (channel == null) {
            return;
        }
        List<A4StatsStore.Kick> kicks = store.kicks(channel.name(), 10);
        if (kicks.isEmpty()) {
            reply(context, requester, "No kick history for " + channel.name() + ".");
            return;
        }
        for (A4StatsStore.Kick kick : kicks) {
            reply(context, requester, kick.timestamp() + " " + clean(kick.kicker()) + " kicked "
                    + clean(kick.victim()) + (kick.reason().isBlank() ? "" : ": " + clean(kick.reason())));
        }
    }

    private A4StatsStore.Channel readableChannel(
            ServiceContext context, P10User requester, String[] parts, String usage) {
        if (parts.length < 2 || !validChannel(parts[1])) {
            reply(context, requester, "Usage: " + usage);
            return null;
        }
        A4StatsStore.Channel channel = store.channel(parts[1]).orElse(null);
        if (channel == null) {
            reply(context, requester, "Statistics are not enabled for " + clean(parts[1]) + ".");
            return null;
        }
        boolean allowed = switch (channel.privacy()) {
            case 0 -> true;
            case 1 -> context.networkState().channel(channel.name())
                    .map(current -> current.memberNumerics().contains(requester.numeric()))
                    .orElse(false);
            case 2 -> !requester.accountName().isBlank();
            default -> false;
        };
        if (!allowed) {
            reply(context, requester, "You do not have access to statistics for " + channel.name() + ".");
            return null;
        }
        return channel;
    }

    private void recordMessage(ServiceContext context, P10Event.MessageReceived received) {
        if (!validChannel(received.target())) {
            return;
        }
        A4StatsStore.Channel channel = store.channel(received.target()).orElse(null);
        P10User user = context.networkState().userByNumeric(received.sourceNumeric()).orElse(null);
        P10Channel channelSnapshot = context.networkState().channel(received.target()).orElse(null);
        if (channel == null || user == null || isService(context, user)
                || channelSnapshot == null || !channelSnapshot.memberNumerics().contains(user.numeric())
                || !isMonitored(context, channel.name())) {
            return;
        }
        String message = received.message();
        boolean action = false;
        if (message.startsWith("\u0001")) {
            if (!message.startsWith("\u0001ACTION ") || !message.endsWith("\u0001")) {
                return;
            }
            message = message.substring(8, message.length() - 1);
            action = true;
        }
        long now = now();
        int chars = message.getBytes(StandardCharsets.UTF_8).length;
        int words = message.isBlank() ? 0 : message.trim().split("\\s+").length;
        boolean slaps = false;
        for (String token : message.trim().split("\\s+")) {
            P10User mentioned = context.networkState().userByNick(token).orElse(null);
            if (mentioned != null && !mentioned.numeric().equals(user.numeric())
                    && context.networkState().channel(channel.name())
                            .map(current -> current.memberNumerics().contains(mentioned.numeric()))
                            .orElse(false)) {
                if (action) {
                    store.recordMention(channel.name(), mentioned, now, 1, 1);
                    slaps = true;
                } else {
                    store.recordMention(channel.name(), mentioned, now, 1, 0);
                }
            }
        }
        String lastMessage = (action ? "ACTION " : "TEXT ") + message;
        String quote = message.length() > 20 && message.length() < 200
                ? (action ? "* " + user.nick() + " " + message : message)
                : "";
        int caps = (int) message.chars().filter(character ->
                Character.isUpperCase(character) || character == '?' || character == '!').count();
        String normalizedMessage = message.toLowerCase(Locale.ROOT);
        int foul = foulWords.stream().anyMatch(normalizedMessage::contains) ? 1 : 0;
        long previousSeen = store.previousSeen(channel.name(), user);
        long rating = previousSeen == 0 || now - previousSeen > 600
                ? 120 : Math.max(0, now - previousSeen);
        store.recordMessage(channel.name(), user, now,
                (int) ((now / 3600) % 24), chars, words, action, message.endsWith("?"),
                message.endsWith("!"), hasHappySmiley(message), hasSadSmiley(message),
                caps, 0, slaps ? 1 : 0, foul, rating, lastMessage, quote);
        recordMessageRun(channel.name(), user);
        recordRelations(channel.name(), user, now);
    }

    private void recordMessageRun(String channel, P10User user) {
        String channelKey = channel.toLowerCase(Locale.ROOT);
        MessageRun previous = messageRuns.get(channelKey);
        if (previous == null || !A4StatsStore.identityKey(previous.user())
                .equals(A4StatsStore.identityKey(user))) {
            messageRuns.put(channelKey, new MessageRun(user, 0));
            return;
        }
        if (previous.count() >= 4) {
            store.recordMonologue(channel, user);
            messageRuns.put(channelKey, new MessageRun(user, 0));
        } else {
            messageRuns.put(channelKey, new MessageRun(user, previous.count() + 1));
        }
    }

    private static boolean hasHappySmiley(String message) {
        return containsOneOf(message, ":)", ":-)", ":p", ":-p", ":P", ":-P", ":D", ":-D",
                ":}", ":-}", ":]", ":-]", ";)", ";-)", ";p", ";-p", ";P", ";-P",
                ";D", ";-D", ";}", ";-}", ";]", ";-]");
    }

    private static boolean hasSadSmiley(String message) {
        return containsOneOf(message, ":(", ":-(", ":c", ":-c", ":C", ":-C", ":[", ":-[",
                ":{", ":-{", ";(", ";-(", ";c", ";-c", ";C", ";-C", ";[", ";-[", ";{", ";-{");
    }

    private static boolean containsOneOf(String message, String... values) {
        for (String value : values) {
            if (message.contains(value)) {
                return true;
            }
        }
        return false;
    }

    private void recordRelations(String channel, P10User user, long timestamp) {
        String channelKey = channel.toLowerCase(Locale.ROOT);
        ArrayDeque<RecentSpeaker> recent = recentSpeakers.computeIfAbsent(channelKey, ignored -> new ArrayDeque<>());
        Iterator<RecentSpeaker> iterator = recent.iterator();
        while (iterator.hasNext()) {
            RecentSpeaker previous = iterator.next();
            if (previous.timestamp() < timestamp - RELATION_WINDOW_SECONDS) {
                iterator.remove();
            } else if (!A4StatsStore.identityKey(previous.user())
                    .equals(A4StatsStore.identityKey(user))) {
                store.recordRelation(channel, previous.user(), user, timestamp);
            }
        }
        recent.addLast(new RecentSpeaker(user, timestamp));
        while (recent.size() > RELATION_WINDOW_MESSAGES) {
            recent.removeFirst();
        }
    }

    private void recordOperatorModes(ServiceContext context, P10Event.ChannelModesChanged changed) {
        if (!isMonitored(context, changed.channel().name())) {
            return;
        }
        P10User actor = context.networkState().userByNumeric(changed.sourceNumeric()).orElse(null);
        if (actor == null || isService(context, actor)) {
            return;
        }
        boolean adding = true;
        int argumentIndex = 0;
        long timestamp = now();
        for (char mode : changed.modeChange().toCharArray()) {
            if (mode == '+') {
                adding = true;
            } else if (mode == '-') {
                adding = false;
            } else if (mode == 'o') {
                if (argumentIndex >= changed.arguments().size()) {
                    break;
                }
                P10User target = context.networkState()
                        .userByNumeric(changed.arguments().get(argumentIndex++)).orElse(null);
                if (target != null) {
                    store.recordActivity(changed.channel().name(), actor, timestamp,
                            "MODE " + (adding ? "+o " : "-o ") + target.nick(),
                            adding ? 1 : 0, adding ? 0 : 1, 0, 0);
                }
            } else if (isMemberMode(mode) || hasModeArgument(mode, adding)) {
                if (argumentIndex < changed.arguments().size()) {
                    argumentIndex++;
                }
            }
        }
    }

    private void recordActivity(
            ServiceContext context, String channel, P10User user, long now, String activity) {
        if (!isService(context, user) && isMonitored(context, channel)) {
            store.recordActivity(channel, user, now, activity, 0, 0, 0, 0);
        }
    }

    private boolean isMonitored(ServiceContext context, String channel) {
        if (store.channel(channel).isEmpty()) {
            return false;
        }
        P10Channel current = context.networkState().channel(channel).orElse(null);
        if (current == null || !current.memberNumerics().contains(context.serviceNumeric())) {
            return false;
        }
        return context.networkState().userByNick(channelServiceNick)
                .map(chanService -> current.memberNumerics().contains(chanService.numeric()))
                .orElse(false);
    }

    private void syncChannels(ServiceContext context) {
        for (A4StatsStore.Channel statsChannel : store.activeChannels()) {
            P10Channel channel = context.networkState().channel(statsChannel.name()).orElse(null);
            boolean hasUsers = channel != null && channel.memberNumerics().stream()
                    .map(numeric -> context.networkState().userByNumeric(numeric).orElse(null))
                    .filter(java.util.Objects::nonNull)
                    .anyMatch(user -> !isService(context, user));
            boolean hasChannelService = channel != null && context.networkState().userByNick(channelServiceNick)
                    .map(user -> channel.memberNumerics().contains(user.numeric()))
                    .orElse(false);
            boolean shouldJoin = hasUsers && hasChannelService;
            boolean isJoined = channel != null && channel.memberNumerics().contains(context.serviceNumeric());
            if (shouldJoin && !isJoined) {
                context.joinChannel(statsChannel.name());
            } else if (!shouldJoin && isJoined) {
                context.partChannel(statsChannel.name(), "A4Stats monitoring is no longer active");
            }
        }
    }

    private boolean isService(ServiceContext context, P10User user) {
        return user.nick().equalsIgnoreCase(channelServiceNick)
                || user.numeric().equals(context.serviceNumeric())
                || !context.serverNumeric().isBlank()
                        && user.serverNumeric().equals(context.serverNumeric())
                || context.networkState().serverByNumeric(user.serverNumeric())
                        .map(server -> server.modes().contains('s'))
                        .orElse(false);
    }

    private static boolean isOperator(P10User user) {
        return user.modes().contains('o');
    }

    private static boolean isMemberMode(char mode) {
        return "ovqahy".indexOf(mode) >= 0;
    }

    private static boolean hasModeArgument(char mode, boolean adding) {
        return mode == 'b' || mode == 'e' || mode == 'k'
                || (mode == 'j' || mode == 'H' || mode == 'l') && adding;
    }

    private static boolean validChannel(String channel) {
        return channel != null && channel.matches("[#&][^\\s,\\u0007]{1,63}");
    }

    private static int parsePrivacy(String value) {
        return value.matches("[012]") ? Integer.parseInt(value) : -1;
    }

    private static int parseBounded(String value, int minimum, int maximum) {
        try {
            int parsed = Integer.parseInt(value);
            return parsed < minimum || parsed > maximum ? -1 : parsed;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static String sqlPattern(String pattern) {
        StringBuilder result = new StringBuilder(pattern.length());
        for (char character : pattern.toCharArray()) {
            switch (character) {
                case '*' -> result.append('%');
                case '?' -> result.append('_');
                case '%', '_', '\\' -> result.append('\\').append(character);
                default -> result.append(character);
            }
        }
        return result.toString();
    }

    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("\\p{Cntrl}", " ").trim();
    }

    private static void reply(ServiceContext context, P10User requester, String message) {
        String safeMessage = clean(message);
        context.reply(requester.numeric(), safeMessage.substring(0, Math.min(safeMessage.length(), 350)));
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }
}
