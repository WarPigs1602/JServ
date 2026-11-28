package net.midiandmore.jserv;

import java.util.Locale;
import java.util.List;
import java.util.stream.Collectors;

public final class InfoServiceFactory implements P10ServiceFactory {
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("VERSION", "VERSION", "Show the JServ version."),
            new ServiceCommandHelp.Command("NETWORK", "NETWORK", "Show the current counts of servers, users and channels."),
            new ServiceCommandHelp.Command("SERVER", "SERVER <name>", "Show details for a known server."),
            new ServiceCommandHelp.Command("SERVERLIST", "SERVERLIST [pattern]",
                    "List connected servers, user counts and measured link latency."),
            new ServiceCommandHelp.Command("USERSTATS", "USERSTATS [server]",
                    "Show online, authenticated, operator and away-user counts."),
            new ServiceCommandHelp.Command("CHANNEL", "CHANNEL <name>", "Show a visible channel's members, modes and topic."),
            new ServiceCommandHelp.Command("WHOIS", "WHOIS <nick>", "Show visible information about a network user."));

    @Override
    public String type() {
        return "info";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return (context, sourceNumeric, sourceNick, message) -> {
            String[] parts = message.trim().split("\\s+", 2);
            String command = parts[0].toUpperCase(Locale.ROOT);
            switch (command) {
                case "HELP" -> {
                    if (parts.length == 2) {
                        ServiceCommandHelp.help(context, sourceNumeric, "InfoServ", COMMANDS, parts[1]);
                    } else {
                        ServiceCommandHelp.showCommands(context, sourceNumeric, "InfoServ", COMMANDS);
                    }
                }
                case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(
                        context, sourceNumeric, "InfoServ", COMMANDS);
                case "VERSION" -> context.reply(sourceNumeric, "JServ P10 services 1.0-SNAPSHOT");
                case "NETWORK" -> {
                    P10NetworkState state = context.networkState();
                    int servers = state.servers().size();
                    int users = state.users().size();
                    int channels = state.channels().size();
                    context.reply(sourceNumeric, "Network: "
                            + countLabel(servers, "server") + ", "
                            + countLabel(users, "user") + ", "
                            + countLabel(channels, "channel"));
                }
                case "SERVER" -> {
                    if (parts.length < 2) {
                        context.reply(sourceNumeric, "Usage: SERVER <name>");
                        break;
                    }
                    P10Server server = context.networkState().serverByName(parts[1]).orElse(null);
                    if (server == null) {
                        context.reply(sourceNumeric, "Unknown server: " + parts[1]);
                        break;
                    }
                    String parent = server.parentNumeric().isEmpty() ? "root" : server.parentNumeric();
                    String linkState = server.linkState().name().toLowerCase(Locale.ROOT).replace('_', ' ');
                    context.reply(sourceNumeric, server.name() + " (" + server.numeric() + "): "
                            + server.description() + "; link " + linkState + "; parent " + parent);
                }
                case "SERVERLIST" -> {
                    String pattern = parts.length < 2 ? "*" : parts[1];
                    List<P10Server> servers = context.networkState().servers().stream()
                            .filter(server -> server.linkState() == P10Server.LinkState.LINKED)
                            .filter(server -> globMatches(pattern, server.name()))
                            .sorted(java.util.Comparator.comparing(P10Server::name, String.CASE_INSENSITIVE_ORDER))
                            .toList();
                    if (servers.isEmpty()) {
                        context.reply(sourceNumeric, "No connected servers match " + clean(pattern) + ".");
                        break;
                    }
                    for (P10Server server : servers) {
                        long userCount = context.networkState().users().stream()
                                .filter(user -> user.serverNumeric().equals(server.numeric()))
                                .count();
                        java.util.OptionalLong latencyValue = context.serverLatencyMs(server.numeric());
                        String latency = latencyValue.isPresent()
                                ? latencyValue.getAsLong() + " ms"
                                : "unknown";
                        context.reply(sourceNumeric, server.name() + " (" + server.numeric() + "): "
                                + countLabel((int) userCount, "user") + "; lag " + latency + "; "
                                + clean(server.description()));
                    }
                    context.reply(sourceNumeric, "--- End of list. " + servers.size() + " servers.");
                }
                case "USERSTATS" -> {
                    P10NetworkState state = context.networkState();
                    String serverNumeric = "";
                    String serverName = "";
                    if (parts.length > 1) {
                        P10Server server = state.serverByName(parts[1]).orElse(null);
                        if (server == null) {
                            context.reply(sourceNumeric, "Unknown server: " + clean(parts[1]));
                            break;
                        }
                        serverNumeric = server.numeric();
                        serverName = server.name() + ": ";
                    }
                    String selectedServer = serverNumeric;
                    List<P10User> users = state.users().stream()
                            .filter(user -> selectedServer.isEmpty()
                                    || user.serverNumeric().equals(selectedServer))
                            .toList();
                    long authenticated = users.stream().filter(user -> !user.accountName().isBlank()).count();
                    long operators = users.stream().filter(user -> user.modes().contains('o')).count();
                    long away = users.stream().filter(user -> !user.awayMessage().isBlank()).count();
                    context.reply(sourceNumeric, serverName + countLabel(users.size(), "user")
                            + "; " + authenticated + " authenticated; " + operators + " operators; "
                            + away + " away");
                }
                case "CHANNEL" -> {
                    if (parts.length < 2) {
                        context.reply(sourceNumeric, "Usage: CHANNEL <name>");
                        break;
                    }
                    P10Channel channel = context.networkState().channel(parts[1]).orElse(null);
                    if (channel == null || isHiddenFrom(channel, sourceNumeric)) {
                        context.reply(sourceNumeric, "Unknown channel: " + parts[1]);
                        break;
                    }
                    String channelModes = channel.modes().stream()
                            .sorted()
                            .map(String::valueOf)
                            .collect(Collectors.joining());
                    String details = channel.name() + ": "
                            + countLabel(channel.memberNumerics().size(), "member")
                            + "; modes " + (channelModes.isEmpty() ? "none" : "+" + channelModes);
                    if (!channel.topic().isEmpty()) {
                        details += "; topic: " + channel.topic().replaceAll("\\p{Cntrl}", " ");
                    }
                    context.reply(sourceNumeric, details);
                }
                case "WHOIS" -> {
                    if (parts.length < 2) {
                        context.reply(sourceNumeric, "Usage: WHOIS <nick>");
                        break;
                    }
                    P10NetworkState state = context.networkState();
                    P10User user = state.userByNick(parts[1]).orElse(null);
                    if (user == null) {
                        context.reply(sourceNumeric, "No such nick: " + clean(parts[1]));
                        break;
                    }

                    String realName = clean(user.realName());
                    context.reply(sourceNumeric, user.nick() + (realName.isEmpty() ? "" : ": " + realName));
                    P10Server server = state.serverByNumeric(user.serverNumeric()).orElse(null);
                    if (server != null) {
                        context.reply(sourceNumeric, "On " + server.name() + ": " + clean(server.description()));
                    }
                    if (!user.accountName().isEmpty()) {
                        context.reply(sourceNumeric, "Account: " + clean(user.accountName()));
                    }
                    if (user.signonTimestamp() > 0) {
                        long connectedFor = Math.max(0,
                                System.currentTimeMillis() / 1000 - user.signonTimestamp());
                        context.reply(sourceNumeric, "Connected for: " + RequestService.duration(connectedFor));
                    }
                    if (!user.awayMessage().isEmpty()) {
                        context.reply(sourceNumeric, "Away: " + clean(user.awayMessage()));
                    }
                    if (!user.modes().contains('k')
                            && (!user.modes().contains('n') || user.numeric().equals(sourceNumeric))) {
                        String channels = state.channels().stream()
                                .filter(channel -> channel.memberNumerics().contains(user.numeric()))
                                .filter(channel -> !isHiddenFrom(channel, sourceNumeric))
                                .map(channel -> memberPrefix(channel, user.numeric()) + channel.name())
                                .collect(Collectors.joining(" "));
                        if (!channels.isEmpty()) {
                            context.reply(sourceNumeric, "Channels: " + channels);
                        }
                    }
                }
                default -> context.reply(sourceNumeric, "Unknown command. Try HELP.");
            }
        };
    }

    private static String memberPrefix(P10Channel channel, String numeric) {
        var modes = channel.memberModes().getOrDefault(numeric, java.util.Set.of());
        if (modes.contains('q')) {
            return "~";
        }
        if (modes.contains('a')) {
            return "&";
        }
        if (modes.contains('o')) {
            return "@";
        }
        if (modes.contains('h')) {
            return "%";
        }
        if (modes.contains('v')) {
            return "+";
        }
        return "";
    }

    private static boolean isHiddenFrom(P10Channel channel, String sourceNumeric) {
        return (channel.modes().contains('p') || channel.modes().contains('s'))
                && !channel.memberNumerics().contains(sourceNumeric);
    }

    private static boolean globMatches(String pattern, String value) {
        StringBuilder regex = new StringBuilder("^");
        for (char character : pattern.toLowerCase(Locale.ROOT).toCharArray()) {
            if (character == '*') {
                regex.append(".*");
            } else if (character == '?') {
                regex.append('.');
            } else {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(character)));
            }
        }
        return value.toLowerCase(Locale.ROOT).matches(regex.append('$').toString());
    }

    private static String clean(String value) {
        return value.replaceAll("\\p{Cntrl}", " ");
    }

    private static String countLabel(int count, String singular) {
        return count + " " + singular + (count == 1 ? "" : "s");
    }
}
