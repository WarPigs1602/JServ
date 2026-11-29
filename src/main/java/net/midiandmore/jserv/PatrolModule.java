package net.midiandmore.jserv;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/** PATROLJOIN, PATROLPART and PATROLLIST; ported from the newserv patrol module. */
final class PatrolModule implements OperServModule {
    private static final long CLONE_LIFETIME = 900;
    private static final long CHECK_INTERVAL = 10;
    private static final int MAX_CLONE_COUNT = 3;
    private static final int MAX_NICK = 30;
    private static final int MAX_IDENT = 10;
    private static final int MAX_HOST = 63;
    private static final int MAX_REAL = 50;

    private static final class Patrol {
        private final String channel;
        private String numeric;
        private long created;

        private Patrol(String channel) {
            this.channel = channel;
        }
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("patroljoin", OperServService.NO_OPER, 1,
                    "Usage: patroljoin <channel>\nJoins a patrol client to a channel."),
            new Spec("patrolpart", OperServService.NO_OPER, 1,
                    "Usage: patrolpart <#id>\nRemoves a patrol client from a channel."),
            new Spec("patrollist", OperServService.NO_OPER, 0, "Usage: patrollist\nLists patrol channels."));

    private final List<Patrol> patrols = new ArrayList<>();
    private long nextCheck;

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        return switch (command.name()) {
            case "patroljoin" -> args.length < 1 ? host.usage(context, actor, command)
                    : join(host, context, actor, args[0]);
            case "patrolpart" -> args.length < 1 ? host.usage(context, actor, command)
                    : part(host, context, actor, args[0]);
            default -> list(host, context, actor);
        };
    }

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        if (now >= nextCheck) {
            nextCheck = now + CHECK_INTERVAL;
            check(context, now);
        }
    }

    @Override
    public void onNetworkEvent(Host host, ServiceContext context, P10Event event) {
        if (event instanceof P10Event.UserRemoved removed) {
            for (Patrol patrol : patrols) {
                if (removed.user().numeric().equals(patrol.numeric)) {
                    patrol.numeric = null;
                }
            }
        }
    }

    private boolean join(Host host, ServiceContext context, P10User actor, String channel) {
        if (patrols.stream().anyMatch(patrol -> patrol.channel.equalsIgnoreCase(channel))) {
            host.tell(context, actor, "Done.");
            return true;
        }
        P10Channel existing = context.networkState().channel(channel).orElse(null);
        if (existing == null) {
            host.tell(context, actor, "Could not join channel.");
            return false;
        }
        patrols.add(new Patrol(existing.name()));
        check(context, Instant.now().getEpochSecond());
        host.tell(context, actor, "Done.");
        return true;
    }

    private boolean part(Host host, ServiceContext context, P10User actor, String channel) {
        Patrol patrol = patrols.stream().filter(candidate -> candidate.channel.equalsIgnoreCase(channel))
                .findFirst().orElse(null);
        if (patrol == null) {
            host.tell(context, actor, "Could not part channel.");
            return false;
        }
        patrols.remove(patrol);
        quit(context, patrol);
        host.tell(context, actor, "Done.");
        return true;
    }

    private boolean list(Host host, ServiceContext context, P10User actor) {
        for (Patrol patrol : patrols) {
            P10User user = patrol.numeric == null ? null
                    : context.networkState().userByNumeric(patrol.numeric).orElse(null);
            host.tell(context, actor, patrol.channel + " - "
                    + (user == null ? "Not currently joined." : host.describe(user)));
        }
        host.tell(context, actor, "End of list.");
        return true;
    }

    private void check(ServiceContext context, long now) {
        for (Patrol patrol : patrols) {
            if (patrol.numeric != null && context.networkState().userByNumeric(patrol.numeric).isEmpty()) {
                patrol.numeric = null;
            }
            if (patrol.numeric != null && patrol.created > now - CLONE_LIFETIME) {
                continue;
            }
            quit(context, patrol);
            if (context.networkState().channel(patrol.channel).isEmpty()) {
                continue;
            }
            try {
                String numeric = generateClone(context);
                patrol.numeric = numeric;
                patrol.created = now;
                context.joinChannelAs(numeric, patrol.channel);
            } catch (IllegalStateException | IllegalArgumentException ex) {
                // Link not synchronized or a name clash; the next check tries again.
                if (patrol.numeric != null) {
                    quit(context, patrol);
                }
            }
        }
    }

    private static void quit(ServiceContext context, Patrol patrol) {
        String numeric = patrol.numeric;
        patrol.numeric = null;
        if (numeric != null && context.networkState().userByNumeric(numeric).isPresent()) {
            try {
                context.quitUser(numeric, "Signing off");
            } catch (IllegalArgumentException ex) {
                // Already gone.
            }
        }
    }

    // ---------------------------------------------------------- clone generation

    static String generateClone(ServiceContext context) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        List<P10User> candidates = context.networkState().users().stream()
                .filter(user -> !user.serverNumeric().equals(context.serverNumeric()) && !user.modes().contains('o')
                        && !user.modes().contains('k'))
                .toList();
        int maxNick = Math.min(MAX_NICK, Math.max(9, candidates.stream()
                .mapToInt(user -> user.nick().length()).max().orElse(9)));
        String nick = null;
        for (int attempt = 0; attempt < 20 && (nick == null
                || context.networkState().userByNick(nick).isPresent()); attempt++) {
            nick = attempt == 0 ? nickFromUsers(candidates, maxNick) : null;
            if (nick == null || nick.isEmpty()) {
                nick = randomNick(random.nextInt(7, Math.min(13, maxNick) + 1));
            }
        }
        P10User identSource = pick(candidates);
        String ident = identSource != null && identSource.ident().length() <= MAX_IDENT
                && !identSource.ident().isBlank() ? identSource.ident()
                : randomIdent(random.nextInt(4, 9));
        String host = null;
        String ip = "";
        for (int attempt = 0; attempt < 20 && host == null; attempt++) {
            P10User donor = pick(candidates);
            if (donor != null && usableHost(donor, candidates)) {
                host = donor.host();
                ip = donor.ipAddress();
            }
        }
        if (host == null) {
            host = randomHost();
        }
        if (ip.isEmpty() || ip.contains(":")) {
            ip = random.nextInt(1, 224) + "." + random.nextInt(256) + "." + random.nextInt(256) + "."
                    + random.nextInt(1, 255);
        }
        P10User realSource = pick(candidates);
        String realName = realSource != null && !realSource.realName().isBlank()
                && realSource.realName().length() <= MAX_REAL ? realSource.realName()
                : randomText(random.nextInt(15, 40));
        return context.introduceUser(nick, ident, host, ip, realName, "i");
    }

    private static boolean usableHost(P10User donor, List<P10User> candidates) {
        String host = donor.host();
        if (host.length() > MAX_HOST || !host.contains(".") || host.matches("[0-9.:]+")
                || !host.matches("[A-Za-z0-9.:-]+")) {
            return false;
        }
        return candidates.stream().filter(user -> user.host().equalsIgnoreCase(host)).count() <= MAX_CLONE_COUNT;
    }

    private static P10User pick(List<P10User> users) {
        return users.isEmpty() ? null : users.get(ThreadLocalRandom.current().nextInt(users.size()));
    }

    /** Glues pieces of two or three existing nicknames together. */
    private static String nickFromUsers(List<P10User> candidates, int maxNick) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (candidates.isEmpty()) {
            return null;
        }
        int limit = Math.max(3, maxNick - random.nextInt(0, 8));
        int pieces = random.nextInt(2, 4);
        StringBuilder nick = new StringBuilder();
        for (int piece = 0; piece <= pieces; piece++) {
            String source = pick(candidates).nick();
            int copy = random.nextInt(1, source.length() / 2 + 4);
            for (int index = 0; index < copy && index < source.length() && nick.length() < limit; index++) {
                nick.append(source.charAt(index));
            }
        }
        return nick.toString();
    }

    private static String randomNick(int size) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String weird = "\\|[{]}";
        StringBuilder nick = new StringBuilder();
        for (int index = 0; index < size; index++) {
            if (random.nextInt(60) % 16 == 0 && index > 0) {
                nick.append(weird.charAt(random.nextInt(weird.length())));
                continue;
            }
            char letter = (char) ('a' + random.nextInt(26));
            if (index > 0 && random.nextInt(10) == 0) {
                nick.append((char) ('0' + random.nextInt(10)));
            } else {
                nick.append(random.nextInt(41) % 8 == 0 ? Character.toUpperCase(letter) : letter);
            }
        }
        return nick.toString();
    }

    private static String randomIdent(int size) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder ident = new StringBuilder();
        for (int index = 0; index < size; index++) {
            ident.append(index > 0 && random.nextInt(8) == 0 ? (char) ('0' + random.nextInt(10))
                    : (char) ('a' + random.nextInt(26)));
        }
        return ident.toString();
    }

    private static String randomHost() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int labels = random.nextInt(3, 5);
        List<String> parts = new ArrayList<>();
        for (int label = 0; label < labels - 1; label++) {
            parts.add(randomIdent(random.nextInt(3, 9)));
        }
        parts.add(List.of("com", "net", "org", "de", "se", "nl").get(random.nextInt(6)));
        return String.join(".", parts).toLowerCase(Locale.ROOT);
    }

    private static String randomText(int size) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < size; index++) {
            text.append(index > 3 && index < size - 3 && random.nextInt(6) == 0 ? ' '
                    : (char) ('a' + random.nextInt(26)));
        }
        return text.toString();
    }
}
