package net.midiandmore.jserv;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Registered and custom virtual hosts; ported from the standalone hostserv-service. */
final class HostServService implements P10Service {
    private static final long FLAGS_PRIVILEGED = 0x20 | 0x40 | 0x200;
    private static final long VHOST_CHANGE_INTERVAL_SECONDS = 7L * 24 * 60 * 60;
    private static final String HOST_CHARACTERS = "[a-zA-Z0-9.:\\-/_´\\[\\]|]+";
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("VERSION", "VERSION", "Show the HostServ version."),
            new ServiceCommandHelp.Command("VHOST", "VHOST <ident> <host>",
                    "Set your virtual host on your authenticated account; changes are limited to once every seven days."),
            new ServiceCommandHelp.Command("WHOAMI", "WHOAMI", "Show your current nick and account."),
            new ServiceCommandHelp.Command("UHOST", "UHOST <nick> <ident> <host>",
                    "Set another user's virtual host; requires HostServ privilege."));

    private final ChanServStore store;
    private final String registeredHostSuffix;

    HostServService(ChanServStore store, String registeredHostSuffix) {
        this.store = store;
        this.registeredHostSuffix = registeredHostSuffix;
    }

    @Override
    public void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.UserIntroduced introduced) {
            applyHost(context, introduced.user());
        } else if (event instanceof P10Event.UserAccountChanged changed) {
            applyHost(context, changed.current());
        } else if (event instanceof P10Event.UserModesChanged changed
                && changed.previous().modes().contains('x') != changed.current().modes().contains('x')) {
            applyHost(context, changed.current());
        }
    }

    @Override
    public void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        String[] args = message.trim().split("\\s+");
        P10User user = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        if (user == null || args.length == 0 || args[0].isBlank()) {
            return;
        }
        boolean privileged = privileged(user);
        String command = args[0].toUpperCase(Locale.ROOT);
        switch (command) {
            case "VERSION" -> context.reply(sourceNumeric, "HostServ service 1.0-SNAPSHOT (JServ)");
            case "HELP" -> {
                if (args.length == 2) {
                    help(context, sourceNumeric, args[1].toUpperCase(Locale.ROOT), privileged);
                } else {
                    showCommands(context, sourceNumeric, privileged);
                }
            }
            case "SHOWCOMMANDS" -> showCommands(context, sourceNumeric, privileged);
            case "WHOAMI" -> {
                if (privileged) {
                    context.reply(sourceNumeric, "Nick: " + user.nick() + ", account: " + user.accountName());
                } else {
                    denied(context, sourceNumeric);
                }
            }
            case "VHOST" -> setOwnVhost(context, user, args, privileged);
            case "UHOST" -> setUserVhost(context, user, args, privileged);
            default -> denied(context, sourceNumeric);
        }
    }

    private void help(ServiceContext context, String numeric, String command, boolean privileged) {
        List<ServiceCommandHelp.Command> available = availableCommands(privileged);
        if (available.stream().noneMatch(entry -> entry.name().equalsIgnoreCase(command))) {
            denied(context, numeric);
            return;
        }
        ServiceCommandHelp.help(context, numeric, "HostServ", available, command);
    }

    private void showCommands(ServiceContext context, String numeric, boolean privileged) {
        ServiceCommandHelp.showCommands(context, numeric, "HostServ", availableCommands(privileged));
    }

    private static List<ServiceCommandHelp.Command> availableCommands(boolean privileged) {
        if (privileged) {
            return COMMANDS;
        }
        List<ServiceCommandHelp.Command> available = new ArrayList<>();
        for (ServiceCommandHelp.Command command : COMMANDS) {
            if (!command.name().equals("WHOAMI") && !command.name().equals("UHOST")) {
                available.add(command);
            }
        }
        return List.copyOf(available);
    }

    private void setOwnVhost(ServiceContext context, P10User user, String[] args, boolean privileged) {
        String numeric = user.numeric();
        if (args.length < 3) {
            context.reply(numeric, "Usage: VHOST <ident> <host>");
            return;
        }
        if (user.accountName().isBlank() || !store.accountExists(user.accountName())) {
            context.reply(numeric, "You must be authenticated to a registered account to set a VHost.");
            return;
        }
        long now = Instant.now().getEpochSecond();
        long lastChange = store.vhost(user.accountName()).map(ChanServStore.VHost::changedAt).orElse(0L);
        if (!privileged && lastChange > 0 && now - lastChange < VHOST_CHANGE_INTERVAL_SECONDS) {
            context.reply(numeric, "You can only change your VHost once every seven days.");
            return;
        }
        String error = validate(args[1], args[2]);
        if (error != null) {
            context.reply(numeric, error);
            return;
        }
        store.saveVhost(user.accountName(), args[1], args[2], now);
        sendHost(context, user, args[1], args[2]);
        context.reply(numeric, args[1] + "@" + args[2] + " is now your VHost.");
    }

    private void setUserVhost(ServiceContext context, P10User actor, String[] args, boolean privileged) {
        String numeric = actor.numeric();
        if (!privileged || actor.accountName().isBlank()) {
            denied(context, numeric);
            return;
        }
        if (args.length < 4) {
            context.reply(numeric, "Usage: UHOST <nick> <ident> <host>");
            return;
        }
        P10User target = context.networkState().userByNick(args[1]).orElse(null);
        if (target == null) {
            context.reply(numeric, "User not found.");
            return;
        }
        String error = validate(args[2], args[3]);
        if (error != null) {
            context.reply(numeric, error);
            return;
        }
        if (!target.accountName().isBlank() && store.accountExists(target.accountName())) {
            store.saveVhost(target.accountName(), args[2], args[3], Instant.now().getEpochSecond());
        }
        sendHost(context, target, args[2], args[3]);
        context.reply(numeric, target.nick() + " has now the VHost: " + args[2] + "@" + args[3]);
        context.reply(target.numeric(), actor.nick() + " changed your VHost to " + args[2] + "@" + args[3]);
    }

    private void applyHost(ServiceContext context, P10User user) {
        if (user.nick().isBlank() || user.ident().isBlank()) {
            return;
        }
        boolean registeredHost = user.modes().contains('x');
        String ident = user.ident();
        String vhost = null;
        if (!user.accountName().isBlank() && store.accountExists(user.accountName())) {
            Optional<ChanServStore.VHost> configured = store.vhost(user.accountName());
            if (configured.isPresent()) {
                ident = configured.get().ident();
                if (!registeredHost) {
                    vhost = configured.get().host();
                }
            }
        }
        if (registeredHost) {
            String account = user.accountName().isBlank() ? user.nick() : user.accountName();
            vhost = account + registeredHostSuffix;
        }
        if (vhost != null && validProtocolParameter(vhost) && validProtocolParameter(ident)) {
            sendHost(context, user, ident, vhost);
        }
    }

    private void sendHost(ServiceContext context, P10User user, String ident, String host) {
        context.sendRaw(context.serverNumeric() + " SH " + user.numeric() + " " + ident + " " + host);
    }

    private static boolean validProtocolParameter(String value) {
        return !value.isBlank() && value.chars().noneMatch(
                character -> Character.isWhitespace(character) || Character.isISOControl(character)
                        || character == ':');
    }

    private static String validate(String ident, String host) {
        if (ident.length() > 10 || host.length() > 63) {
            return "The VHost is too long.";
        }
        if (ident.isEmpty() || host.isEmpty()) {
            return "The VHost is too short.";
        }
        if (!ident.matches(HOST_CHARACTERS) || !host.matches(HOST_CHARACTERS)) {
            return "The VHost contains invalid characters.";
        }
        return null;
    }

    private boolean privileged(P10User user) {
        return !user.accountName().isBlank() && (store.accountFlags(user.accountName()) & FLAGS_PRIVILEGED) != 0;
    }

    private static void denied(ServiceContext context, String numeric) {
        context.reply(numeric, "Unknown command, or access denied.");
    }
}
