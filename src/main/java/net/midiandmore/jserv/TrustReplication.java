package net.midiandmore.jserv;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.logging.Level;
import java.util.logging.Logger;

final class TrustReplication {
    private static final Logger LOG = Logger.getLogger(TrustReplication.class.getName());
    private static final Pattern SERVER_MASK_TOKEN = Pattern.compile("[A-Za-z0-9.*?-]{1,255}");

    private static final class Snapshot {
        private final int id;
        private final int totalLines;
        private final MessageDigest digest = sha1();
        private final List<TrustStore.Group> groups = new ArrayList<>();
        private final List<TrustStore.Host> hosts = new ArrayList<>();
        private final List<Runnable> pendingMutations = new ArrayList<>();
        private int nextLine = 2;
        private boolean ignored;

        private Snapshot(int id, int totalLines, boolean ignored) {
            this.id = id;
            this.totalLines = totalLines;
            this.ignored = ignored;
        }
    }

    private final TrustStore store;
    private final String role;
    private final String masterServer;
    private final List<String> serviceMasks;
    private Snapshot snapshot;
    private boolean synced;
    private long nextRequestAt;
    private int replicationId;

    TrustReplication(TrustStore store, String role, String masterServer, List<String> serviceMasks) {
        this.store = store;
        this.role = role;
        this.masterServer = masterServer;
        this.serviceMasks = List.copyOf(serviceMasks);
        this.synced = !"slave".equals(role);
    }

    boolean enabled() {
        return !"standalone".equals(role);
    }

    synchronized void onTimer(ServiceContext context) {
        if (!"slave".equals(role) || synced || System.currentTimeMillis() / 1000 < nextRequestAt) {
            return;
        }
        nextRequestAt = System.currentTimeMillis() / 1000 + 60;
        context.networkState().serverByName(masterServer)
                .ifPresent(server -> send(context, server, "trrequeststart", ""));
    }

    synchronized void onMessage(
            ServiceContext context, P10User source, String message) {
        if (!enabled() || source == null || !source.modes().contains('o') || !source.modes().contains('k')) {
            return;
        }
        P10Server home = context.networkState().serverByNumeric(source.serverNumeric()).orElse(null);
        if (home == null || !home.modes().contains('s')) {
            return;
        }
        String[] parts = message.split(" ", 3);
        if (parts.length < 2 || !"XSB1".equals(parts[0])) {
            return;
        }
        String command = parts[1].toLowerCase(Locale.ROOT);
        String data = parts.length > 2 ? parts[2] : "";
        if ("master".equals(role) && "trrequeststart".equals(command)) {
            sendSnapshot(context, false);
            return;
        }
        if (!"slave".equals(role) || !home.name().equalsIgnoreCase(masterServer)) {
            return;
        }
        try {
            switch (command) {
                case "trinit" -> beginSnapshot(data);
                case "trdata" -> {
                    if (snapshot != null) {
                        appendSnapshot(data);
                    }
                }
                case "trfini" -> {
                    if (snapshot != null) {
                        finishSnapshot(data);
                    }
                }
                default -> receiveDelta(command, data);
            }
        } catch (IllegalArgumentException | IllegalStateException ex) {
            snapshot = null;
            synced = false;
            LOG.log(Level.WARNING, "Rejected Newserv Trusts XSB message " + command, ex);
        }
    }

    synchronized void broadcast(ServiceContext context, String command, String payload) {
        if (!"master".equals(role)) {
            return;
        }
        for (P10Server server : context.networkState().servers()) {
            if (server.numeric().equals(context.serverNumeric())
                    || !server.modes().contains('s')
                    || serviceMasks.stream().noneMatch(mask -> matches(mask, server.name()))) {
                continue;
            }
            send(context, server, command, payload);
        }
    }

    synchronized void requestResync(ServiceContext context) {
        if (!"slave".equals(role)) {
            return;
        }
        synced = false;
        snapshot = null;
        nextRequestAt = 0;
        onTimer(context);
    }

    synchronized void forceResync(ServiceContext context) {
        if ("master".equals(role)) {
            sendSnapshot(context, true);
        }
    }

    private void sendSnapshot(ServiceContext context, boolean force) {
        List<TrustStore.Group> groups = store.groups();
        List<TrustStore.Host> hosts = store.hosts();
        List<String> rows = new ArrayList<>();
        for (TrustStore.Group group : groups) {
            rows.add("G " + serialize(group));
            hosts.stream().filter(host -> host.groupId() == group.id())
                    .forEach(host -> rows.add("H " + serialize(host)));
        }
        int totalLines = rows.size() + 2;
        int id = replicationId % 10_000 + 1;
        replicationId = id;
        MessageDigest digest = sha1();
        String init = id + " 1 " + (force ? "1" : "0") + " " + totalLines;
        sendSnapshotLine(context, "trinit", init, digest);
        int lineNumber = 2;
        for (String row : rows) {
            sendSnapshotLine(context, "trdata", id + " " + lineNumber++ + " " + row, digest);
        }
        String checksum = HexFormat.of().formatHex(digest.digest());
        sendSnapshotLine(context, "trfini", id + " " + lineNumber + " " + checksum, null);
    }

    private void sendSnapshotLine(ServiceContext context, String command, String data, MessageDigest digest) {
        if (digest != null) {
            digest.update((data + "\n").getBytes(StandardCharsets.UTF_8));
        }
        broadcast(context, command, data);
    }

    private void send(ServiceContext context, P10Server server, String command, String payload) {
        P10User destination = context.networkState().userByNick(xsbNick(server.name())).orElse(null);
        if (destination == null) {
            return;
        }
        String line = context.serviceNumeric() + " P " + destination.numeric()
                + " :XSB1 " + command + (payload.isBlank() ? "" : " " + payload);
        context.sendRaw(line);
    }

    private void beginSnapshot(String data) {
        String[] fields = data.split(" ", -1);
        if (fields.length != 4) {
            throw new IllegalArgumentException("Invalid trinit frame");
        }
        int id = parsePositive(fields[0], "replication ID");
        requireLineNumber(fields[1], 1);
        int forced = parseBounded(fields[2], 0, 1, "force flag");
        int total = parseBounded(fields[3], 2, 1_000_000, "line count");
        boolean ignored = forced == 0 && synced;
        if (ignored) {
            snapshot = null;
            return;
        }
        snapshot = new Snapshot(id, total, false);
        updateDigest(snapshot, data);
    }

    private void appendSnapshot(String data) {
        Snapshot current = requireSnapshot();
        String[] fields = data.split(" ", 3);
        if (fields.length != 3 || parsePositive(fields[0], "replication ID") != current.id) {
            throw new IllegalArgumentException("Invalid trdata frame");
        }
        int lineNumber = parsePositive(fields[1], "line number");
        if (lineNumber != current.nextLine || lineNumber >= current.totalLines) {
            throw new IllegalArgumentException("Unexpected trdata line number");
        }
        current.nextLine++;
        if (current.ignored) {
            return;
        }
        updateDigest(current, data);
        String[] record = fields[2].split(" ", 2);
        if (record.length != 2) {
            throw new IllegalArgumentException("Invalid Trusts snapshot row");
        }
        switch (record[0]) {
            case "G" -> current.groups.add(parseGroup(record[1]));
            case "H" -> current.hosts.add(parseHost(record[1]));
            default -> throw new IllegalArgumentException("Unknown Trusts snapshot row type");
        }
    }

    private void finishSnapshot(String data) {
        Snapshot current = requireSnapshot();
        String[] fields = data.split(" ", -1);
        if (fields.length != 3 || parsePositive(fields[0], "replication ID") != current.id
                || parsePositive(fields[1], "line number") != current.totalLines
                || current.nextLine != current.totalLines) {
            throw new IllegalArgumentException("Invalid trfini frame");
        }
        if (!current.ignored) {
            byte[] calculated = current.digest.digest();
            byte[] supplied;
            try {
                supplied = HexFormat.of().parseHex(fields[2]);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid Trusts snapshot digest", ex);
            }
            if (!MessageDigest.isEqual(calculated, supplied)) {
                throw new IllegalArgumentException("Trusts snapshot digest mismatch");
            }
            store.replaceSnapshot(current.groups, current.hosts);
            synced = true;
        }
        snapshot = null;
        if (synced) {
            current.pendingMutations.forEach(Runnable::run);
        }
    }

    private void receiveDelta(String command, String data) {
        if (!synced) {
            return;
        }
        Runnable mutation = switch (command) {
            case "traddgroup", "trmodifygroup" -> () -> updateGroup(data);
            case "traddhost", "trmodifyhost" -> () -> updateHost(data);
            case "trdelgroup" -> () -> deleteGroup(data);
            case "trdelhost" -> () -> deleteHost(data);
            default -> null;
        };
        if (mutation == null) {
            return;
        }
        if (snapshot != null && !snapshot.ignored) {
            snapshot.pendingMutations.add(mutation);
        } else {
            mutation.run();
        }
    }

    private void updateGroup(String data) {
        store.upsertGroup(parseGroup(data));
    }

    private void updateHost(String data) {
        store.upsertHost(parseHost(data));
    }

    private void deleteGroup(String data) {
        store.deleteGroup(parsePositive(data, "group ID"));
    }

    private void deleteHost(String data) {
        store.deleteHost(parsePositive(data, "host ID"));
    }

    private Snapshot requireSnapshot() {
        if (snapshot == null) {
            throw new IllegalArgumentException("Trusts data arrived outside a snapshot");
        }
        return snapshot;
    }

    private static void updateDigest(Snapshot snapshot, String frame) {
        snapshot.digest.update((frame + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static TrustStore.Group parseGroup(String value) {
        String[] fields = value.split(",", -1);
        if (fields.length != 12) {
            throw new IllegalArgumentException("Invalid Trusts group serialization");
        }
        return new TrustStore.Group(
                parsePositive(fields[0], "group ID"), fields[1],
                parseBounded(fields[2], 0, 1_000_000, "trustedfor"),
                parseBounded(fields[3], 0, Integer.MAX_VALUE, "flags"),
                parseBounded(fields[4], 0, 1_000, "maxperident"),
                parseBounded(fields[5], 0, Integer.MAX_VALUE, "maxusage"),
                parseNonNegativeLong(fields[6], "expires"),
                parseNonNegativeLong(fields[7], "last seen"),
                parseNonNegativeLong(fields[8], "last max usage reset"),
                fields[9], fields[10], fields[11]);
    }

    private static TrustStore.Host parseHost(String value) {
        String[] fields = value.split(",", -1);
        if (fields.length != 8) {
            throw new IllegalArgumentException("Invalid Trusts host serialization");
        }
        int groupId = parsePositive(fields[0], "group ID");
        TrustCidr cidr = TrustCidr.parse(fields[1])
                .orElseThrow(() -> new IllegalArgumentException("Invalid Trusts CIDR"));
        int nodeBits = parseBounded(fields[7], 0, 128, "node bits");
        if (cidr.network().length == 4 && nodeBits >= 96) {
            nodeBits -= 96;
        }
        if (nodeBits > cidr.network().length * 8) {
            throw new IllegalArgumentException("Invalid Trusts node prefix");
        }
        return new TrustStore.Host(
                parsePositive(fields[2], "host ID"), groupId, cidr,
                parseBounded(fields[3], 0, Integer.MAX_VALUE, "max usage"),
                parseNonNegativeLong(fields[4], "last seen"),
                parseNonNegativeLong(fields[5], "created"),
                parseBounded(fields[6], 0, 1_000, "max per node"), nodeBits);
    }

    static String serialize(TrustStore.Group group) {
        return String.join(",", Integer.toString(group.id()), group.name(),
                Integer.toString(group.trustedFor()), Integer.toString(group.flags()),
                Integer.toString(group.maxPerIdent()), Integer.toString(group.maxUsage()),
                Long.toString(group.expires()), Long.toString(group.lastSeen()),
                Long.toString(group.lastMaxUserReset()), group.createdBy(),
                group.contact(), group.comment());
    }

    static String serialize(TrustStore.Host host) {
        int nodeBits = host.nodeBits() + (host.cidr().network().length == 4 ? 96 : 0);
        return String.join(",", Integer.toString(host.groupId()), host.cidr().display(),
                Integer.toString(host.id()), Integer.toString(host.maxUsage()),
                Long.toString(host.lastSeen()), Long.toString(host.created()),
                Integer.toString(host.maxPerNode()), Integer.toString(nodeBits));
    }

    static String xsbNick(String serverName) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(serverName.getBytes(StandardCharsets.UTF_8));
            return "XSB1-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 is unavailable for Newserv XSB compatibility", ex);
        }
    }

    private static MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 is unavailable for Newserv XSB compatibility", ex);
        }
    }

    private static int parsePositive(String value, String field) {
        return parseBounded(value, 1, Integer.MAX_VALUE, field);
    }

    private static int parseBounded(String value, int minimum, int maximum, String field) {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < minimum || parsed > maximum) {
                throw new IllegalArgumentException("Invalid " + field);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid " + field, ex);
        }
    }

    private static long parseNonNegativeLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0) {
                throw new IllegalArgumentException("Invalid " + field);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid " + field, ex);
        }
    }

    private static void requireLineNumber(String value, int expected) {
        if (parsePositive(value, "line number") != expected) {
            throw new IllegalArgumentException("Unexpected Trusts snapshot line number");
        }
    }

    private static boolean matches(String mask, String value) {
        if (!SERVER_MASK_TOKEN.matcher(mask).matches()) {
            return false;
        }
        StringBuilder regex = new StringBuilder("^");
        for (char character : mask.toLowerCase(Locale.ROOT).toCharArray()) {
            if (character == '*') {
                regex.append(".*");
            } else if (character == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(character)));
            }
        }
        return Pattern.compile(regex.append('$').toString())
                .matcher(value.toLowerCase(Locale.ROOT)).matches();
    }
}
