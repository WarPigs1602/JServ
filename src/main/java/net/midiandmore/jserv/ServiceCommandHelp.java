package net.midiandmore.jserv;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

final class ServiceCommandHelp {
    record Command(String name, String usage, String description) {
    }

    private ServiceCommandHelp() {
    }

    static void showCommands(ServiceContext context, String numeric, String serviceName, List<Command> commands) {
        showCommands(context, numeric, serviceName, commands, message -> context.reply(numeric, message));
    }

    static void showCommands(ServiceContext context, String numeric, String serviceName, List<Command> commands,
            Consumer<String> send) {
        send.accept(serviceName + " commands:");
        List<Command> sorted = commands.stream()
                .sorted(Comparator.comparing(Command::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        int commandWidth = sorted.stream().map(Command::name).mapToInt(String::length).max().orElse(0);
        for (Command command : sorted) {
            String name = command.name().toUpperCase(Locale.ROOT);
            send.accept(name + " ".repeat(commandWidth - command.name().length())
                    + "  -  " + command.description());
        }
        send.accept("Use HELP <command> for details.");
    }

    static void help(
            ServiceContext context, String numeric, String serviceName, List<Command> commands, String commandName) {
        help(serviceName, commands, commandName, message -> context.reply(numeric, message));
    }

    static void help(String serviceName, List<Command> commands, String commandName, Consumer<String> send) {
        String normalized = commandName.toUpperCase(Locale.ROOT);
        for (Command command : commands) {
            if (command.name().equalsIgnoreCase(normalized)) {
                send.accept(uppercaseCommand(command.usage()));
                send.accept(command.description());
                return;
            }
        }
        send.accept("No detailed help for " + normalized + " in " + serviceName + ".");
    }

    static void showCommandDetails(ServiceContext context, String numeric, String usage, List<String> details) {
        context.reply(numeric, uppercaseCommand(usage));
        for (String line : details) {
            if (!line.isBlank()) {
                context.reply(numeric, startsWithUsageLabel(line) ? uppercaseCommand(line) : line);
            }
        }
    }

    private static String uppercaseCommand(String text) {
        int commandStart = 0;
        if (text.regionMatches(true, 0, "Usage:", 0, 6)) {
            commandStart = 6;
        } else if (text.regionMatches(true, 0, "Syntax:", 0, 7)) {
            commandStart = 7;
        }
        while (commandStart < text.length() && Character.isWhitespace(text.charAt(commandStart))) {
            commandStart++;
        }
        int commandEnd = commandStart;
        while (commandEnd < text.length() && !Character.isWhitespace(text.charAt(commandEnd))) {
            commandEnd++;
        }
        if (commandStart == commandEnd) {
            return text;
        }
        return text.substring(0, commandStart)
                + text.substring(commandStart, commandEnd).toUpperCase(Locale.ROOT)
                + text.substring(commandEnd);
    }

    private static boolean startsWithUsageLabel(String text) {
        return text.regionMatches(true, 0, "Usage:", 0, 6)
                || text.regionMatches(true, 0, "Syntax:", 0, 7);
    }
}
