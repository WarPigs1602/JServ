package net.midiandmore.jserv;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** SPLITLIST, SPLITADD and SPLITDEL; ported from the newserv splitlist module. */
final class SplitListModule implements OperServModule {
    private static final int CLIENT_SERVER = 0x01;
    private static final int HUB = 0x02;
    private static final int SERVICE = 0x04;
    private static final int CHANSERV = 0x08;
    private static final int SPAMSCAN = 0x10;
    private static final int CRITICAL_SERVICE = 0x20;
    private static final String FLAG_CHARS = "chsQSX";
    private static final int[] FLAG_BITS = {CLIENT_SERVER, HUB, SERVICE, CHANSERV, SPAMSCAN, CRITICAL_SERVICE};
    private static final int MAX_SERVER_NAME = 63;

    private record Split(String name, long since, int type) {
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("splitlist", OperServService.NO_STAFF, 0,
                    "Usage: splitlist\nLists servers currently split from the network."),
            new Spec("splitlistrelay", OperServService.NO_RELAY, 0,
                    "Usage: splitlistrelay\nSame as splitlist, but for the relay."),
            new Spec("splitdel", OperServService.NO_OPER, 1,
                    "Usage: splitdel <pattern>\nRemoves splits matching the pattern from the list."),
            new Spec("splitadd", OperServService.NO_OPER, 3,
                    "Usage: splitadd <servername> [+flags] [split time as unix timestamp]\n"
                            + "Adds a server as split from the network.\n"
                            + "Flags:\n"
                            + " +c: Client server\n"
                            + " +h: Hub server\n"
                            + " +s: Service\n"
                            + " +Q: Q/CServe\n"
                            + " +S: S/spamscan\n"
                            + " +X: Other critical service\n"
                            + "If no flags are given, an attempt to figure them out from the server modes will be made."));

    private final List<Split> splits = new ArrayList<>();

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        if (event instanceof P10Event.ServerIntroduced introduced) {
            remove(introduced.server().name());
        } else if (event instanceof P10Event.ServerRemoved removed) {
            P10Server server = removed.server();
            if (!server.numeric().equals(context.serverNumeric()) && find(server.name()) == null) {
                splits.add(new Split(server.name(), Instant.now().getEpochSecond(), typeOf(server)));
            }
        }
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "splitlist", "splitlistrelay" -> list(host, context, actor);
            case "splitdel" -> args.length < 1 ? host.usage(context, actor, command)
                    : delete(host, context, actor, args[0]);
            default -> args.length < 1 ? host.usage(context, actor, command) : add(host, context, actor, args);
        };
    }

    private boolean list(Host host, ServiceContext context, P10User actor) {
        if (splits.isEmpty()) {
            host.tell(context, actor, "There currently aren't any registered splits.");
            return true;
        }
        long now = Instant.now().getEpochSecond();
        host.tell(context, actor, "Server Status Split for");
        for (Split split : splits) {
            host.tell(context, actor, split.name() + " M.I.A. " + RequestService.duration(now - split.since())
                    + " (" + printFlags(split.type()) + ")");
        }
        host.tell(context, actor, "--- End of splitlist");
        return true;
    }

    private boolean delete(Host host, ServiceContext context, P10User actor, String pattern) {
        var matcher = GlineStore.glob(pattern);
        int before = splits.size();
        splits.removeIf(split -> matcher.matcher(split.name()).matches());
        int count = before - splits.size();
        if (count > 0) {
            host.wall(context, OperServService.NO_OPERED, OperServService.NL_MISC,
                    host.describe(actor) + " used SPLITDEL on " + pattern);
        }
        host.tell(context, actor, count + " " + (count != 1 ? "splits" : "split") + " deleted.");
        return true;
    }

    private boolean add(Host host, ServiceContext context, P10User actor, String[] args) {
        String name = args[0];
        if (context.networkState().serverByName(name).isPresent()) {
            host.tell(context, actor, "Server " + name + " is linked right now, refusing to add split.");
            return false;
        }
        if (find(name) != null) {
            host.tell(context, actor, "There is a split for " + name + " already.");
            return false;
        }
        if (name.length() > MAX_SERVER_NAME || name.chars().anyMatch(
                character -> Character.isISOControl(character) || character == ':')) {
            host.tell(context, actor, "Invalid server name (max: " + MAX_SERVER_NAME + " characters).");
            return false;
        }
        int type;
        if (args.length > 1) {
            Integer parsed = parseFlags(args[1]);
            if (parsed == null) {
                host.tell(context, actor, "Flag string " + args[1] + " contained invalid flags.");
                return false;
            }
            type = parsed;
        } else {
            type = guessType(name);
        }
        long since = Instant.now().getEpochSecond();
        if (args.length > 2) {
            try {
                since = Long.parseLong(args[2]);
            } catch (NumberFormatException ex) {
                host.tell(context, actor, args[2] + " is out of range for a timestamp.");
                return false;
            }
        }
        splits.add(new Split(name, since, type));
        host.tell(context, actor, "Added split for " + name + " ("
                + RequestService.duration(Instant.now().getEpochSecond() - since) + " ago) with flags "
                + printFlags(type) + ".");
        return true;
    }

    private Split find(String name) {
        return splits.stream().filter(split -> split.name().equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    private void remove(String name) {
        splits.removeIf(split -> split.name().equalsIgnoreCase(name));
    }

    private static int typeOf(P10Server server) {
        int type = 0;
        if (server.modes().contains('s')) {
            type |= SERVICE;
        }
        if (server.modes().contains('h')) {
            type |= HUB;
        }
        return type == 0 ? CLIENT_SERVER : type;
    }

    /** Without server modes only the name is available; "service" style names are treated as services. */
    private static int guessType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("services") || lower.contains(".services.")) {
            return SERVICE;
        }
        return lower.startsWith("hub") ? HUB : CLIENT_SERVER;
    }

    private static Integer parseFlags(String spec) {
        int type = 0;
        boolean adding = true;
        for (char flag : spec.toCharArray()) {
            if (flag == '+') {
                adding = true;
            } else if (flag == '-') {
                adding = false;
            } else {
                int index = FLAG_CHARS.indexOf(flag);
                if (index < 0) {
                    return null;
                }
                type = adding ? type | FLAG_BITS[index] : type & ~FLAG_BITS[index];
            }
        }
        return type;
    }

    private static String printFlags(int type) {
        StringBuilder text = new StringBuilder("+");
        for (int index = 0; index < FLAG_BITS.length; index++) {
            if ((type & FLAG_BITS[index]) != 0) {
                text.append(FLAG_CHARS.charAt(index));
            }
        }
        return text.toString();
    }
}
