package net.midiandmore.jserv;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** WHOWAS and WHOWASCHASE for operators; ported from the newserv whowas module. */
final class WhowasModule implements OperServModule {
    private static final int DEFAULT_RECORDS = 10000;
    private static final int MAX_RECORDS = 1_000_000;
    private static final int MAX_CHANNELS = 20;
    private static final long CHASE_MAX_AGE = 900;
    private static final int DEFAULT_LIMIT = 500;
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yy HH:mm:ss").withZone(ZoneId.systemDefault());

    private enum Type {
        QUIT, KILL, RENAME
    }

    private record Record(Type type, long timestamp, P10User user, List<String> channels, String reason,
            String newNick) {
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("whowas", OperServService.NO_OPER, 2,
                    "Usage: whowas <mask> ?limit?\nLooks up information about recently disconnected users."),
            new Spec("whowaschase", OperServService.NO_OPER, 2,
                    "Usage: whowaschase <nick>\nFinds most-recent whowas record for a nick."));

    private final Deque<Record> records = new ArrayDeque<>();
    private final int capacity;

    WhowasModule(Map<String, String> options) {
        int configured = DEFAULT_RECORDS;
        try {
            configured = Integer.parseInt(options.getOrDefault("whowasRecords", String.valueOf(DEFAULT_RECORDS)));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("whowasRecords must be a number");
        }
        if (configured < 1 || configured > MAX_RECORDS) {
            throw new IllegalArgumentException("whowasRecords must be between 1 and " + MAX_RECORDS);
        }
        this.capacity = configured;
    }

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        long now = Instant.now().getEpochSecond();
        if (event instanceof P10Event.UserRemoved removed) {
            P10User user = removed.user();
            if (user.serverNumeric().equals(context.serverNumeric())) {
                return;
            }
            String reason = removed.reason() == null ? "" : removed.reason();
            Type type = reason.startsWith("Killed") || reason.startsWith("G-lined") ? Type.KILL : Type.QUIT;
            add(new Record(type, now, user, channelNames(removed.channels().stream().map(P10Channel::name)),
                    reason, ""));
        } else if (event instanceof P10Event.NickChanged changed
                && !changed.current().serverNumeric().equals(context.serverNumeric())) {
            List<String> channels = context.networkState().channels().stream()
                    .filter(channel -> channel.memberNumerics().contains(changed.current().numeric()))
                    .map(P10Channel::name).toList();
            add(new Record(Type.RENAME, now, changed.previous(), channelNames(channels.stream()), "",
                    changed.current().nick()));
        }
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        if (args.length < 1) {
            return host.usage(context, actor, command);
        }
        if (command.name().equals("whowaschase")) {
            long now = Instant.now().getEpochSecond();
            Iterator<Record> newestFirst = records.descendingIterator();
            while (newestFirst.hasNext()) {
                Record record = newestFirst.next();
                if (record.timestamp() < now - CHASE_MAX_AGE) {
                    break;
                }
                if (record.user().nick().equalsIgnoreCase(args[0])) {
                    show(host, context, actor, record);
                    host.tell(context, actor, "Done.");
                    return true;
                }
            }
            host.tell(context, actor, "No whowas record found.");
            return true;
        }
        int limit = DEFAULT_LIMIT;
        if (args.length > 1) {
            try {
                limit = Integer.parseInt(args[1]);
            } catch (NumberFormatException ex) {
                return host.usage(context, actor, command);
            }
        }
        var pattern = GlineStore.glob(args[0]);
        int matches = 0;
        for (Record record : records) {
            P10User user = record.user();
            if (pattern.matcher(user.nick() + "!" + user.ident() + "@" + user.host()).matches()) {
                matches++;
                if (matches <= limit) {
                    show(host, context, actor, record);
                } else if (matches == limit + 1) {
                    host.tell(context, actor, "--- More than " + limit + " matches, skipping the rest");
                }
            }
        }
        host.tell(context, actor, "--- Found " + matches + " entries.");
        return true;
    }

    private void show(Host host, ServiceContext context, P10User actor, Record record) {
        P10User user = record.user();
        String mask = user.nick() + "!" + user.ident() + "@" + user.host()
                + (user.accountName().isBlank() ? "" : "/" + user.accountName())
                + " [" + user.ipAddress() + "] (+" + modes(user) + ")";
        String stamp = "[" + TIME_FORMAT.format(Instant.ofEpochSecond(record.timestamp())) + "] ";
        if (record.type() == Type.RENAME) {
            host.tell(context, actor, stamp + "NICK " + mask + " r(" + user.realName() + ") -> "
                    + record.newNick());
        } else {
            host.tell(context, actor, stamp + record.type().name() + " " + mask + " r(" + user.realName() + "): "
                    + record.reason());
        }
        host.tell(context, actor, "Channels: " + (record.channels().isEmpty() ? "(No channels.)"
                : String.join(", ", record.channels())));
    }

    private void add(Record record) {
        records.addLast(record);
        while (records.size() > capacity) {
            records.removeFirst();
        }
    }

    private static List<String> channelNames(java.util.stream.Stream<String> names) {
        return new ArrayList<>(names.limit(MAX_CHANNELS).toList());
    }

    private static String modes(P10User user) {
        StringBuilder text = new StringBuilder();
        user.modes().stream().sorted().forEach(text::append);
        return text.toString();
    }
}
