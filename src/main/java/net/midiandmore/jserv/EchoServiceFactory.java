package net.midiandmore.jserv;

public final class EchoServiceFactory implements P10ServiceFactory {
    private static final java.util.List<ServiceCommandHelp.Command> COMMANDS = java.util.List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("ECHO", "ECHO <text>", "Repeat the supplied text."));

    @Override
    public String type() {
        return "echo";
    }

    @Override
    public P10Service create(ServiceDefinition definition) {
        return (context, sourceNumeric, sourceNick, message) -> {
            String trimmed = message.trim();
            String[] parts = trimmed.split("\\s+", 2);
            switch (parts[0].toUpperCase(java.util.Locale.ROOT)) {
                case "HELP" -> {
                    if (parts.length == 2) {
                        ServiceCommandHelp.help(context, sourceNumeric, "EchoServ", COMMANDS, parts[1]);
                    } else {
                        ServiceCommandHelp.showCommands(context, sourceNumeric, "EchoServ", COMMANDS);
                    }
                }
                case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(
                        context, sourceNumeric, "EchoServ", COMMANDS);
                case "ECHO" -> {
                    if (parts.length < 2 || parts[1].isBlank()) {
                        context.reply(sourceNumeric, "Usage: ECHO <text>");
                    } else {
                        context.reply(sourceNumeric, parts[1]);
                    }
                }
                default -> context.reply(sourceNumeric, "Unknown command. Try HELP.");
            }
        };
    }
}
