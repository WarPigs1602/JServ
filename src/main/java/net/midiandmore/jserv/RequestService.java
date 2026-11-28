package net.midiandmore.jserv;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Channel service requests (ChanServ / SpamScan); ported from the newserv request module. */
final class RequestService implements P10Service {
    private static final long BLOCK_CHANNEL_NOTICE_SECONDS = 7L * 24 * 3600;
    private static final long BLOCK_ACCOUNT_NOTICE_SECONDS = 2L * 24 * 3600;
    private static final long BLOCK_EXTENSION_SECONDS = 300;
    private static final long FASTTRACK_TIMEOUT_SECONDS = 3600;
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("REQUESTBOT", "REQUESTBOT <#channel>",
                    "Request ChanServ for a channel where you are an authenticated channel operator."),
            new ServiceCommandHelp.Command("REQUESTOP", "REQUESTOP <#channel> [<nick>]",
                    "Request operator status when the channel has no operators; requires sufficient connection age."),
            new ServiceCommandHelp.Command("REQUESTSPAMSCAN", "REQUESTSPAMSCAN <#channel>",
                    "Request SpamScan for a channel with ChanServ present."),
            new ServiceCommandHelp.Command("ADDBLOCK", "ADDBLOCK <mask> <duration> <reason>",
                    "Add a request block; IRC operator only."),
            new ServiceCommandHelp.Command("DELBLOCK", "DELBLOCK <pattern>",
                    "Remove a request block; IRC operator only."),
            new ServiceCommandHelp.Command("LISTBLOCKS", "LISTBLOCKS",
                    "List active request blocks; IRC operator only."),
            new ServiceCommandHelp.Command("STATS", "STATS",
                    "Show request counters; IRC operator only."));

    private record FastTrack(int targets, long refillTime) {
    }

    private record Block(String pattern, String reason, String creator, long created, long expires) {
    }

    private final ChanServStore store;
    private final Database database;
    private final SpamDatabase spamDatabase;
    private final String configuredChanServNick;
    private final String configuredSpamScanNick;
    private String chanServNick;
    private String spamScanNick;
    private final long minConnectSeconds;
    private final int fastTrackTargets;
    private final Map<String, FastTrack> fastTrack = new HashMap<>();
    private int total;
    private int success;
    private int failed;
    private int blocked;

    RequestService(ChanServStore store, Database database, Map<String, String> options) {
        this.store = store;
        this.database = database;
        this.configuredChanServNick = options.getOrDefault("chanservNick", "");
        this.configuredSpamScanNick = options.getOrDefault("spamscanNick", "");
        this.minConnectSeconds = Long.parseLong(options.getOrDefault("minConnectSeconds", "300"));
        this.fastTrackTargets = Integer.parseInt(options.getOrDefault("fastTrackTargets", "2"));
        try {
            this.spamDatabase = new SpamDatabase(database, store);
            try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_request_blocks ("
                        + "pattern VARCHAR(255) PRIMARY KEY, reason VARCHAR(255) NOT NULL, "
                        + "creator VARCHAR(255) NOT NULL, created BIGINT NOT NULL, expires BIGINT NOT NULL)");
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open request storage", ex);
        }
    }

    @Override
    public synchronized void onMessage(ServiceContext context, String sourceNumeric, String sourceNick,
            String message) {
        P10User user = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        if (user == null) {
            return;
        }
        chanServNick = resolveNick(context, configuredChanServNick, "chanserv", "ChanServ");
        spamScanNick = resolveNick(context, configuredSpamScanNick, "spamscan", "SpamScan");
        String[] parts = message.trim().split("\\s+", 4);
        if (parts.length == 0 || parts[0].isEmpty()) {
            return;
        }
        String command = parts[0].toUpperCase(Locale.ROOT);
        boolean oper = user.modes().contains('o');
        switch (command) {
            case "SHOWCOMMANDS" -> showCommands(context, user, oper);
            case "HELP" -> {
                List<ServiceCommandHelp.Command> available = availableCommands(oper);
                if (parts.length == 2) {
                    if (available.stream().noneMatch(entry -> entry.name().equalsIgnoreCase(parts[1]))) {
                        context.reply(sourceNumeric, "Unknown command.");
                    } else {
                        ServiceCommandHelp.help(context, sourceNumeric, "RequestServ", available, parts[1]);
                    }
                } else {
                    ServiceCommandHelp.showCommands(context, sourceNumeric, "RequestServ", available);
                }
            }
            case "REQUESTBOT" -> requestBot(context, user, parts);
            case "REQUESTSPAMSCAN" -> requestSpamScan(context, user, parts);
            case "REQUESTOP" -> requestOp(context, user, parts);
            case "ADDBLOCK", "DELBLOCK", "LISTBLOCKS", "STATS" -> {
                if (!oper) {
                    context.reply(sourceNumeric, "Sorry, this command is not available to you.");
                    return;
                }
                switch (command) {
                    case "ADDBLOCK" -> addBlock(context, user, message.trim().split("\\s+", 4));
                    case "DELBLOCK" -> delBlock(context, user, parts);
                    case "LISTBLOCKS" -> listBlocks(context, user);
                    default -> stats(context, user);
                }
            }
            default -> context.reply(sourceNumeric, "Unknown command.");
        }
    }

    private static String resolveNick(ServiceContext context, String configured, String type, String fallback) {
        if (!configured.isBlank()) {
            return configured;
        }
        String local = context.localServiceNick(type);
        return local.isEmpty() ? fallback : local;
    }

    private void showCommands(ServiceContext context, P10User user, boolean oper) {
        ServiceCommandHelp.showCommands(
                context, user.numeric(), "RequestServ", availableCommands(oper));
    }

    private static List<ServiceCommandHelp.Command> availableCommands(boolean oper) {
        return oper ? COMMANDS : COMMANDS.subList(0, 5);
    }

    /** Shared checks; returns the channel or null after an error was reported. */
    private P10Channel genericCheck(ServiceContext context, P10User user, String name) {
        String n = user.numeric();
        if (user.accountName().isBlank()) {
            context.reply(n, "Error: You must be authed to perform a service request.");
            return null;
        }
        P10Channel channel = context.networkState().channel(name).orElse(null);
        if (channel == null) {
            context.reply(n, "Error: Channel '" + name + "' does not exist on the network.");
            return null;
        }
        if (!channel.memberNumerics().contains(n)) {
            context.reply(n, "Error: You're not on that channel.");
            return null;
        }
        if (!channel.memberModes().getOrDefault(n, Set.of()).contains('o')) {
            context.reply(n, "Error: You must be op'd on the channel to request a service.");
            return null;
        }
        long now = Instant.now().getEpochSecond();
        Block block = findBlock(channel.name());
        if (block != null) {
            if (block.expires() < now + BLOCK_CHANNEL_NOTICE_SECONDS) {
                context.reply(n, "Error: You are not allowed to request a service to '" + channel.name()
                        + "'. Keep waiting for at least " + duration(block.expires() - now)
                        + " before you try again.");
                extendBlock(block);
            } else {
                context.reply(n, "Error: You are not allowed to request a service to '" + channel.name() + "'.");
            }
            context.reply(n, "Reason: " + block.reason());
            blocked++;
            return null;
        }
        block = findBlock(user.accountName());
        if (block != null && block.expires() < now + BLOCK_ACCOUNT_NOTICE_SECONDS) {
            context.reply(n, "Error: You are not allowed to request a service. Keep waiting for at least "
                    + duration(block.expires() - now) + " before you try again.");
            context.reply(n, "Reason: " + block.reason());
            extendBlock(block);
            blocked++;
            return null;
        }
        return channel;
    }

    private P10User onlineService(ServiceContext context, String nick) {
        P10User service = context.networkState().userByNick(nick).orElse(null);
        if (service == null || context.networkState().serverByNumeric(service.serverNumeric())
                .filter(server -> server.linkState() == P10Server.LinkState.LINKED).isEmpty()) {
            return null;
        }
        return service;
    }

    private void requestBot(ServiceContext context, P10User user, String[] parts) {
        String n = user.numeric();
        if (parts.length < 2) {
            context.reply(n, "Syntax: requestbot <#channel>");
            return;
        }
        total++;
        P10Channel channel = genericCheck(context, user, parts[1]);
        if (channel == null) {
            failed++;
            return;
        }
        P10User bot = onlineService(context, chanServNick);
        if (bot == null) {
            context.reply(n, "Error: " + chanServNick + " does not seem to be online. Please try again later.");
            failed++;
            return;
        }
        if (channel.memberNumerics().contains(bot.numeric()) || store.channel(channel.name()).isPresent()) {
            context.reply(n, "Error: " + chanServNick + " is already on that channel.");
            failed++;
            return;
        }
        if (!tryFastTrack(user.accountName())) {
            context.reply(n, "Sorry, you may not request " + chanServNick
                    + " for another channel at this time. Please try again in an hour.");
            failed++;
            return;
        }
        if (!store.registerChannel(channel.name(), user.accountName(), Instant.now().getEpochSecond())) {
            context.reply(n, "Error: That channel is already registered.");
            failed++;
            return;
        }
        if (!context.joinLocalService(chanServNick, channel.name(), true)) {
            store.removeChannel(channel.name());
            context.reply(n, "Error: " + chanServNick + " is not available on this server.");
            failed++;
            return;
        }
        context.reply(n, "Success! " + chanServNick + " has been added to '" + channel.name() + "'.");
        success++;
    }

    private void requestSpamScan(ServiceContext context, P10User user, String[] parts) {
        String n = user.numeric();
        if (parts.length < 2) {
            context.reply(n, "Syntax: requestspamscan <#channel>");
            return;
        }
        total++;
        P10Channel channel = genericCheck(context, user, parts[1]);
        if (channel == null) {
            failed++;
            return;
        }
        P10User scanner = onlineService(context, spamScanNick);
        if (scanner == null) {
            context.reply(n, "Error: " + spamScanNick + " does not seem to be online. Please try again later.");
            failed++;
            return;
        }
        if (channel.memberNumerics().contains(scanner.numeric()) || spamDatabase.isChannel(channel.name())) {
            context.reply(n, "Error: " + spamScanNick + " is already on that channel.");
            failed++;
            return;
        }
        P10User bot = context.networkState().userByNick(chanServNick).orElse(null);
        if (bot == null || !channel.memberNumerics().contains(bot.numeric())) {
            context.reply(n, "Error: You need " + chanServNick + " in order to be able to request "
                    + spamScanNick + ".");
            failed++;
            return;
        }
        if (!tryFastTrack(user.accountName())) {
            context.reply(n, "Sorry, you may not request " + spamScanNick
                    + " for another channel at this time. Please try again in an hour.");
            failed++;
            return;
        }
        spamDatabase.addChannel(channel.name());
        if (!context.joinLocalService(spamScanNick, channel.name(), true)) {
            spamDatabase.removeChannel(channel.name());
            context.reply(n, "Error: " + spamScanNick + " is not available on this server.");
            failed++;
            return;
        }
        context.reply(n, "Success! " + spamScanNick + " has been added to '" + channel.name() + "'.");
        success++;
    }

    private void requestOp(ServiceContext context, P10User user, String[] parts) {
        String n = user.numeric();
        if (parts.length < 2) {
            context.reply(n, "Syntax: requestop <#channel> [nick]");
            return;
        }
        P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
        if (channel == null) {
            context.reply(n, "Error: Channel '" + parts[1] + "' does not exist on the network.");
            return;
        }
        P10User target = user;
        if (parts.length > 2) {
            target = context.networkState().userByNick(parts[2]).orElse(null);
            if (target == null) {
                context.reply(n, "Error: No such user.");
                return;
            }
        }
        long now = Instant.now().getEpochSecond();
        if (now - user.signonTimestamp() < minConnectSeconds) {
            context.reply(n, "Error: You connected " + duration(now - user.signonTimestamp())
                    + " ago. To request ops you must have been on the network for at least "
                    + duration(minConnectSeconds) + ".");
            return;
        }
        if (now - target.signonTimestamp() < minConnectSeconds) {
            context.reply(n, "Error: The nick you requested op for connected "
                    + duration(now - target.signonTimestamp())
                    + " ago. To request op, it must have been on the network for at least "
                    + duration(minConnectSeconds) + ".");
            return;
        }
        if (!channel.memberNumerics().contains(target.numeric())) {
            context.reply(n, "Error: User " + target.nick() + " is not on channel '" + parts[1] + "'.");
            return;
        }
        int reopped = 0;
        for (String member : channel.memberNumerics()) {
            P10User candidate = context.networkState().userByNumeric(member).orElse(null);
            if (candidate != null && candidate.modes().contains('k') && candidate.nick().length() == 1
                    && !channel.memberModes().getOrDefault(member, Set.of()).contains('o')
                    && !channel.memberModes().getOrDefault(member, Set.of()).contains('y')) {
                context.setChannelMemberMode(channel.name(), member, 'o', true);
                reopped++;
            }
        }
        if (reopped > 0) {
            context.reply(n, reopped == 1 ? "1 service was reopped." : reopped + " services were reopped.");
            return;
        }
        for (String member : channel.memberNumerics()) {
            if (channel.memberModes().getOrDefault(member, Set.of()).contains('o')) {
                context.reply(n, "There are ops on channel '" + parts[1]
                        + "'. This command can only be used if there are no ops.");
                return;
            }
        }
        if (context.networkState().servers().stream()
                .anyMatch(server -> server.linkState() != P10Server.LinkState.LINKED)) {
            context.reply(n, "One or more servers are currently split. Wait until the netsplit is over and try again.");
            return;
        }
        context.setChannelMemberMode(channel.name(), target.numeric(), 'o', true);
        context.reply(n, target == user ? "You have been opped on the specified channel."
                : target.nick() + " has been opped on the specified channel.");
    }

    private boolean tryFastTrack(String account) {
        String key = account.toLowerCase(Locale.ROOT);
        long now = Instant.now().getEpochSecond();
        FastTrack entry = fastTrack.getOrDefault(key, new FastTrack(0, 0));
        if (now > entry.refillTime()) {
            entry = new FastTrack(fastTrackTargets, now + FASTTRACK_TIMEOUT_SECONDS);
        }
        if (entry.targets() == 0) {
            fastTrack.put(key, entry);
            return false;
        }
        fastTrack.put(key, new FastTrack(entry.targets() - 1, entry.refillTime()));
        return true;
    }

    private void addBlock(ServiceContext context, P10User user, String[] parts) {
        String n = user.numeric();
        if (parts.length < 4) {
            context.reply(n, "Syntax: addblock <mask> <duration> <reason>");
            return;
        }
        Block existing = findBlock(parts[1]);
        if (existing != null) {
            context.reply(n, "That mask is already blocked by " + existing.creator()
                    + " (reason: " + existing.reason() + ").");
            return;
        }
        long seconds = parseDuration(parts[2]);
        if (seconds <= 0) {
            context.reply(n, "Invalid duration.");
            return;
        }
        long now = Instant.now().getEpochSecond();
        saveBlock(new Block(parts[1], parts[3], user.accountName().isBlank() ? "unknown" : user.accountName(),
                now, now + seconds));
        context.reply(n, "Blocked channels/accounts matching '" + parts[1] + "' from requesting a service.");
    }

    private void delBlock(ServiceContext context, P10User user, String[] parts) {
        if (parts.length < 2) {
            context.reply(user.numeric(), "Syntax: delblock <mask>");
            return;
        }
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM jserv_request_blocks WHERE pattern = ?")) {
            statement.setString(1, parts[1]);
            context.reply(user.numeric(), statement.executeUpdate() > 0
                    ? "Block for '" + parts[1] + "' was removed." : "There is no such block.");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to remove request block", ex);
        }
    }

    private void listBlocks(ServiceContext context, P10User user) {
        String n = user.numeric();
        context.reply(n, "Mask        By        Expires");
        long now = Instant.now().getEpochSecond();
        for (Block block : blocks()) {
            if (block.expires() > now) {
                context.reply(n, String.format("%-11s %-9s %s %s", block.pattern(), block.creator(),
                        duration(block.expires() - now), block.reason()));
            }
        }
        context.reply(n, "--- End of blocklist");
    }

    private void stats(ServiceContext context, P10User user) {
        String n = user.numeric();
        context.reply(n, "Total requests:      " + total);
        context.reply(n, "Successful requests: " + success);
        context.reply(n, "Failed requests:     " + failed);
        context.reply(n, "- Blocked:           " + blocked);
    }

    private List<Block> blocks() {
        List<Block> result = new ArrayList<>();
        try (Connection connection = database.open();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT pattern, reason, creator, created, expires FROM jserv_request_blocks")) {
            while (rows.next()) {
                result.add(new Block(rows.getString(1), rows.getString(2), rows.getString(3),
                        rows.getLong(4), rows.getLong(5)));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to read request blocks", ex);
        }
        return result;
    }

    private Block findBlock(String name) {
        long now = Instant.now().getEpochSecond();
        for (Block block : blocks()) {
            if (block.expires() > now && globMatches(block.pattern(), name)) {
                return block;
            }
        }
        return null;
    }

    private void saveBlock(Block block) {
        try (Connection connection = database.open();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM jserv_request_blocks WHERE pattern = ?");
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO jserv_request_blocks (pattern, reason, creator, created, expires) "
                             + "VALUES (?, ?, ?, ?, ?)")) {
            delete.setString(1, block.pattern());
            delete.executeUpdate();
            insert.setString(1, block.pattern());
            insert.setString(2, block.reason());
            insert.setString(3, block.creator());
            insert.setLong(4, block.created());
            insert.setLong(5, block.expires());
            insert.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save request block", ex);
        }
    }

    private void extendBlock(Block block) {
        saveBlock(new Block(block.pattern(), block.reason(), block.creator(), block.created(),
                block.expires() + BLOCK_EXTENSION_SECONDS));
    }

    private static boolean globMatches(String glob, String value) {
        StringBuilder regex = new StringBuilder();
        for (char c : glob.toCharArray()) {
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                default -> regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE).matcher(value).matches();
    }

    /** Accepts values like 30m, 2h, 7d, 1w or plain seconds; combinations such as 1d12h are allowed. */
    static long parseDuration(String text) {
        var matcher = Pattern.compile("(\\d+)([smhdw]?)").matcher(text.toLowerCase(Locale.ROOT));
        long total = 0;
        int end = 0;
        while (matcher.find() && matcher.start() == end) {
            long amount = Long.parseLong(matcher.group(1));
            total += amount * switch (matcher.group(2)) {
                case "m" -> 60L;
                case "h" -> 3600L;
                case "d" -> 86400L;
                case "w" -> 604800L;
                default -> 1L;
            };
            end = matcher.end();
        }
        return end == text.length() ? total : -1;
    }

    static String duration(long seconds) {
        if (seconds < 0) {
            seconds = 0;
        }
        StringBuilder out = new StringBuilder();
        long[] units = {86400, 3600, 60, 1};
        String[] names = {"d", "h", "m", "s"};
        for (int i = 0; i < units.length; i++) {
            long amount = seconds / units[i];
            seconds %= units[i];
            if (amount > 0) {
                out.append(amount).append(names[i]);
            }
        }
        return out.isEmpty() ? "0s" : out.toString();
    }
}
