package net.midiandmore.jserv;

import java.util.List;
import java.util.Locale;

final class SearchService implements P10Service {
    private static final int MAX_RESULTS = 20;
    private static final String OPERATOR_ONLY = "Sorry, this command is only available to IRC operators.";
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("CHANNEL", "CHANNEL <text>", "Find visible channels by name."),
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("NICK", "NICK <text>", "Find online nicknames by name."),
            new ServiceCommandHelp.Command("SEARCH", "SEARCH NICK|CHANNEL|TGROUP|THASTRUST [text]",
                    "Search online nicks, visible channels, or users matched by TrustServ."),
            new ServiceCommandHelp.Command("TGROUP", "TGROUP <group>",
                    "Find online users whose most-specific trust belongs to a group."),
            new ServiceCommandHelp.Command("THASTRUST", "THASTRUST",
                    "Find online users matched by a configured trust."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."));

    private static final List<ServiceCommandHelp.Command> PUBLIC_COMMANDS = COMMANDS.stream()
            .filter(command -> !command.name().equals("TGROUP") && !command.name().equals("THASTRUST"))
            .map(command -> command.name().equals("SEARCH")
                    ? new ServiceCommandHelp.Command("SEARCH", "SEARCH NICK|CHANNEL [text]",
                            "Search online nicks or visible channels.")
                    : command)
            .toList();

    private final TrustStore trustStore;

    SearchService(Database database) {
        trustStore = new TrustStore(database);
    }

    private static List<ServiceCommandHelp.Command> availableCommands(ServiceContext context, String numeric) {
        P10User user = context.networkState().userByNumeric(numeric).orElse(null);
        return user != null && user.modes().contains('o') ? COMMANDS : PUBLIC_COMMANDS;
    }

    @Override
    public void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        String[] parts = message.trim().split("\\s+", 3);
        if (parts.length == 0 || parts[0].isEmpty()) {
            context.reply(sourceNumeric, "Use HELP to list available commands.");
            return;
        }
        String command = parts[0].toUpperCase(Locale.ROOT);
        if (command.equals("HELP")) {
            if (parts.length == 2) {
                ServiceCommandHelp.help(context, sourceNumeric, "SearchServ",
                        availableCommands(context, sourceNumeric), parts[1]);
            } else {
                ServiceCommandHelp.showCommands(context, sourceNumeric, "SearchServ",
                        availableCommands(context, sourceNumeric));
            }
            return;
        }
        if (command.equals("SHOWCOMMANDS")) {
            ServiceCommandHelp.showCommands(context, sourceNumeric, "SearchServ",
                    availableCommands(context, sourceNumeric));
            return;
        }
        String kind;
        String query;
        if (command.equals("SEARCH")) {
            if (parts.length < 2) {
                context.reply(sourceNumeric, "Usage: SEARCH NICK|CHANNEL|TGROUP|THASTRUST [text]");
                return;
            }
            kind = parts[1].toUpperCase(Locale.ROOT);
            query = parts.length > 2 ? parts[2] : "";
        } else {
            kind = command;
            query = parts.length > 2 ? parts[1] + " " + parts[2] : parts.length > 1 ? parts[1] : "";
        }
        switch (kind) {
            case "NICK" -> {
                if (query.isBlank()) {
                    context.reply(sourceNumeric, "Usage: NICK <text>");
                } else {
                    searchNicks(context, sourceNumeric, query);
                }
            }
            case "CHANNEL" -> {
                if (query.isBlank()) {
                    context.reply(sourceNumeric, "Usage: CHANNEL <text>");
                } else {
                    searchChannels(context, sourceNumeric, query);
                }
            }
            case "TGROUP" -> {
                if (query.isBlank()) {
                    context.reply(sourceNumeric, "Usage: TGROUP <group>");
                } else {
                    searchTrust(context, sourceNumeric, query);
                }
            }
            case "THASTRUST" -> {
                if (query.isBlank()) {
                    searchTrust(context, sourceNumeric, null);
                } else {
                    context.reply(sourceNumeric, "Usage: THASTRUST");
                }
            }
            default -> context.reply(sourceNumeric, "Search NICK, CHANNEL, TGROUP or THASTRUST.");
        }
    }

    private void searchTrust(ServiceContext context, String numeric, String groupSelector) {
        P10User actor = context.networkState().userByNumeric(numeric).orElse(null);
        if (actor == null || !actor.modes().contains('o')) {
            context.reply(numeric, OPERATOR_ONLY);
            return;
        }

        Integer groupId = null;
        if (groupSelector != null) {
            TrustStore.Group group = trustStore.group(groupSelector).orElse(null);
            if (group == null) {
                context.reply(numeric, "No such trust group.");
                return;
            }
            groupId = group.id();
        }

        List<TrustStore.Host> hosts = trustStore.hosts();
        Integer selectedGroupId = groupId;
        List<String> matches = context.networkState().users().stream()
                .filter(user -> trustStore.match(user.ipAddress(), hosts)
                        .map(host -> selectedGroupId == null || host.groupId() == selectedGroupId)
                        .orElse(false))
                .limit(MAX_RESULTS + 1L)
                .map(P10User::nick)
                .toList();
        report(context, numeric, matches, "nicks");
    }

    private void searchNicks(ServiceContext context, String numeric, String query) {
        List<String> matches = context.networkState().users().stream()
                .filter(user -> contains(user.nick(), query))
                .limit(MAX_RESULTS + 1L)
                .map(P10User::nick)
                .toList();
        report(context, numeric, matches, "nicks");
    }

    private void searchChannels(ServiceContext context, String numeric, String query) {
        List<String> matches = context.networkState().channels().stream()
                .filter(channel -> !isHiddenFrom(channel, numeric))
                .filter(channel -> contains(channel.name(), query))
                .limit(MAX_RESULTS + 1L)
                .map(P10Channel::name)
                .toList();
        report(context, numeric, matches, "channels");
    }

    private static boolean contains(String value, String query) {
        return value.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
    }

    private static boolean isHiddenFrom(P10Channel channel, String numeric) {
        return (channel.modes().contains('p') || channel.modes().contains('s'))
                && !channel.memberNumerics().contains(numeric);
    }

    private static void report(ServiceContext context, String numeric, List<String> matches, String label) {
        boolean truncated = matches.size() > MAX_RESULTS;
        List<String> displayed = truncated ? matches.subList(0, MAX_RESULTS) : matches;
        if (displayed.isEmpty()) {
            context.reply(numeric, "No matching " + label + ".");
            return;
        }
        String prefix = "Matching " + label + ": ";
        String line = prefix;
        for (String match : displayed) {
            String next = line.equals(prefix) ? match : ", " + match;
            if (line.length() + next.length() > 350 && !line.equals(prefix)) {
                context.reply(numeric, line);
                line = prefix + match;
            } else {
                line += next;
            }
        }
        context.reply(numeric, line);
        if (truncated) {
            context.reply(numeric, "Showing the first " + MAX_RESULTS + " matches.");
        }
    }
}
