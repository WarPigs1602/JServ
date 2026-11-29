package net.midiandmore.jserv;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** NICKWATCH, NICKUNWATCH and NICKWATCHES; ported from the newserv nickwatch module. */
final class NickWatchModule implements OperServModule {
    private static final long MAX_DURATION = 7L * 24 * 60 * 60;
    private static final int MAX_WATCHES = 100;
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("dd/MM/yy HH:mm 'GMT'").withZone(ZoneOffset.UTC);

    private static final class Watch {
        private final int id;
        private final String createdBy;
        private final long expiry;
        private final String term;
        private final NickSearch search;
        private int hits;
        private long lastActive;

        private Watch(int id, String createdBy, long expiry, String term, NickSearch search) {
            this.id = id;
            this.createdBy = createdBy;
            this.expiry = expiry;
            this.term = term;
            this.search = search;
        }
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("nickwatch", OperServService.NO_OPER, 255,
                    "Usage: nickwatch ?-d <duration (e.g. 12h5m)>? <nicksearch term>\nAdds a nickwatch entry."),
            new Spec("nickunwatch", OperServService.NO_OPER, 1,
                    "Usage: nickunwatch <#id>\nRemoves a nickwatch entry."),
            new Spec("nickwatches", OperServService.NO_OPER, 0, "Usage: nickwatches\nLists nickwatches."));

    private final List<Watch> watches = new ArrayList<>();
    private final Map<String, List<String>> pending = new LinkedHashMap<>();
    private int nextId = 1;

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "nickwatch" -> add(host, context, actor, command, args);
            case "nickunwatch" -> args.length < 1 ? host.usage(context, actor, command)
                    : remove(host, context, actor, args[0]);
            default -> list(host, context, actor);
        };
    }

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        if (watches.isEmpty()) {
            return;
        }
        if (event instanceof P10Event.UserIntroduced introduced) {
            enqueue(introduced.user(), "new user");
        } else if (event instanceof P10Event.UserAccountChanged changed) {
            if (!changed.current().accountName().isBlank()) {
                enqueue(changed.current(), "logged in with account " + changed.current().accountName());
            }
        } else if (event instanceof P10Event.NickChanged changed) {
            enqueue(changed.current(), "renamed from " + changed.previous().nick());
        } else if (event instanceof P10Event.UserModesChanged changed) {
            enqueue(changed.current(), "umodes +" + modes(changed.previous()) + " -> +" + modes(changed.current()));
        } else if (event instanceof P10Event.MessageReceived message) {
            context.networkState().userByNumeric(message.sourceNumeric())
                    .ifPresent(user -> enqueue(user, message.notice() ? "notice" : "message"));
        } else if (event instanceof P10Event.UserJoined joined) {
            enqueue(joined.user(), "join channel " + joined.channel().name());
        } else if (event instanceof P10Event.ChannelCreated created && created.creator() != null) {
            enqueue(created.creator(), "join channel " + created.channel().name());
        } else if (event instanceof P10Event.UserRemoved removed) {
            pending.remove(removed.user().numeric());
        }
    }

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        if (!pending.isEmpty()) {
            Map<String, List<String>> batch = new LinkedHashMap<>(pending);
            pending.clear();
            for (Watch watch : new ArrayList<>(watches)) {
                for (Map.Entry<String, List<String>> entry : batch.entrySet()) {
                    P10User user = context.networkState().userByNumeric(entry.getKey()).orElse(null);
                    if (user != null && !host.isService(context, user)
                            && watch.search.matches(user, context.networkState())) {
                        watch.hits++;
                        watch.lastActive = now;
                        host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS,
                                "nickwatch(#" + watch.id + ", " + String.join(", ", entry.getValue()) + "): "
                                        + user.nick() + "!" + user.ident() + "@" + user.host() + " ["
                                        + user.ipAddress() + "] (+" + modes(user) + ") (" + user.realName() + ")");
                    }
                }
            }
        }
        for (Watch watch : new ArrayList<>(watches)) {
            if (watch.expiry <= now) {
                host.wall(context, OperServService.NO_OPER, OperServService.NL_HITS, "nickwatch(#" + watch.id
                        + ") by " + watch.createdBy + " expired (" + watch.hits + " hits): " + watch.term);
                watches.remove(watch);
            }
        }
    }

    private boolean add(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        long duration = MAX_DURATION;
        int index = 0;
        while (index < args.length && args[index].startsWith("-")) {
            if (!args[index].equals("-d") || ++index >= args.length) {
                return host.usage(context, actor, command);
            }
            duration = GlineStore.parseDuration(args[index]);
            if (duration <= 0 || duration > MAX_DURATION) {
                host.tell(context, actor, "Invalid duration. Maximum: " + RequestService.duration(MAX_DURATION) + ".");
                return false;
            }
            index++;
        }
        if (index >= args.length) {
            return host.usage(context, actor, command);
        }
        if (watches.size() >= MAX_WATCHES) {
            host.tell(context, actor, "Too many nickwatches (maximum " + MAX_WATCHES + ").");
            return false;
        }
        String term = String.join(" ", java.util.Arrays.asList(args).subList(index, args.length));
        NickSearch search;
        try {
            search = NickSearch.parse(term);
        } catch (NickSearch.ParseException ex) {
            host.tell(context, actor, "Parse error: " + ex.getMessage());
            return false;
        }
        watches.add(new Watch(nextId++, "#" + actor.accountName(),
                Instant.now().getEpochSecond() + duration, term, search));
        host.tell(context, actor, "Done.");
        return true;
    }

    private boolean remove(Host host, ServiceContext context, P10User actor, String selector) {
        int id;
        try {
            id = Integer.parseInt(selector.startsWith("#") ? selector.substring(1) : selector);
        } catch (NumberFormatException ex) {
            id = -1;
        }
        int target = id;
        if (!watches.removeIf(watch -> watch.id == target)) {
            host.tell(context, actor, "Nickwatch #" + id + " not found.");
            return false;
        }
        host.tell(context, actor, "Done.");
        return true;
    }

    private boolean list(Host host, ServiceContext context, P10User actor) {
        host.tell(context, actor, "ID    Created By      Hits    Expires            Last active        Term");
        for (Watch watch : watches) {
            host.tell(context, actor, String.format("%-5d %-15s %-7d %-18s %-18s %s", watch.id, watch.createdBy,
                    watch.hits, time(watch.expiry), time(watch.lastActive), watch.term));
        }
        host.tell(context, actor, "--- End of nickwatches.");
        return true;
    }

    private void enqueue(P10User user, String description) {
        List<String> events = pending.computeIfAbsent(user.numeric(), numeric -> new ArrayList<>());
        if (events.size() < 20) {
            events.add(description);
        }
    }

    private static String time(long seconds) {
        return seconds == 0 ? "(never)" : TIME_FORMAT.format(Instant.ofEpochSecond(seconds));
    }

    private static String modes(P10User user) {
        StringBuilder text = new StringBuilder();
        user.modes().stream().sorted().forEach(text::append);
        return text.toString();
    }
}
