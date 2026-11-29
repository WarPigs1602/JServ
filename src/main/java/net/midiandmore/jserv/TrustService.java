package net.midiandmore.jserv;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class TrustService implements P10Service {
    private static final long CLEANUP_INACTIVE_SECONDS = 60L * 24 * 3600;
    private static final long POLICY_GLINE_SECONDS = 1800;
    private static final String LIMIT_HELP = "https://www.quakenet.org/help/trusts/connection-limit";
    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            command("TRUSTGROUPADD", "TRUSTGROUPADD <name> <trustedfor> <maxperident> <enforceident> <contact> [comment]",
                    "Create a trust group."),
            command("TRUSTGROUPDEL", "TRUSTGROUPDEL <group>", "Delete an empty trust group."),
            command("TRUSTGROUPMODIFY", "TRUSTGROUPMODIFY <group> <field> <value>",
                    "Change trustedfor, maxperident, enforceident, reliableusername, expires, contact, comment, cleanup, protected, or unthrottle."),
            command("TRUSTADD", "TRUSTADD <group> <IP/CIDR>", "Add an IP network to a trust group."),
            command("TRUSTDEL", "TRUSTDEL <group> <IP/CIDR>", "Remove an IP network from a trust group."),
            command("TRUSTHOSTMODIFY", "TRUSTHOSTMODIFY <group> <IP/CIDR> <field> <value>",
                    "Change a host's maxpernode or nodebits."),
            command("TRUSTLIST", "TRUSTLIST [-v] [<group|IP>]", "Show trust groups, hosts, and policy."),
            command("TRUSTSPEW", "TRUSTSPEW <group>", "Show currently connected users in a trust group."),
            command("TRUSTLOG", "TRUSTLOG <group> [limit]", "Show recent changes for a trust group."),
            command("TRUSTLOGGREP", "TRUSTLOGGREP <pattern> [limit]", "Search trust log messages."),
            command("TRUSTCOMMENT", "TRUSTCOMMENT <group> <comment>", "Add a comment to a trust log."),
            command("TRUSTGLINESUGGEST", "TRUSTGLINESUGGEST <ident-pattern>@<IP/CIDR>",
                    "Show online users matched by a simulated G-line."),
            command("TRUSTCLEANUP", "TRUSTCLEANUP", "Remove expired and inactive trust data."),
            command("TRUSTPOLICYIRC", "TRUSTPOLICYIRC [0|1]", "Show or set IRC-side G-line enforcement."),
            command("TRUSTPOLICYAUTH", "TRUSTPOLICYAUTH [0|1]", "Show or set TRUST/IAuth policy enforcement."),
            command("TRUSTSOCKETS", "TRUSTSOCKETS", "List authenticated TRUST/IAuth clients."),
            command("TRUSTRESYNC", "TRUSTRESYNC", "Ask the configured master to resynchronize this slave."),
            command("TRUSTFORCERESYNC", "TRUSTFORCERESYNC", "Force a full trust-data resynchronization."),
            command("HELP", "HELP [command]", "Show command help."),
            command("SHOWCOMMANDS", "SHOWCOMMANDS", "List available commands."));

    private final TrustStore store;
    private final Set<String> developerAccounts;
    private final TrustReplication replication;
    private final TrustPolicyServer policyServer;
    private final String role;
    private boolean enforcePolicyAuth;
    private boolean enforcePolicyIrc;
    private P10NetworkState networkState;
    private String localServer = "";
    private long nextCleanupAt = now() + 24 * 3600;

    TrustService(Database database, Map<String, String> options) {
        store = new TrustStore(database);
        developerAccounts = Arrays.stream(options.getOrDefault("developerAccounts", "").split(","))
                .map(String::trim).filter(value -> !value.isEmpty())
                .map(value -> value.toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toUnmodifiableSet());
        role = option(options, "role", "standalone").toLowerCase(Locale.ROOT);
        if (!Set.of("standalone", "master", "slave").contains(role)) {
            throw new IllegalArgumentException("Trusts role must be standalone, master or slave");
        }
        String masterServer = option(options, "masterServer", "");
        if ("slave".equals(role) && masterServer.isBlank()) {
            throw new IllegalArgumentException("Trusts masterServer is required for slave role");
        }
        List<String> serviceMasks = Arrays.stream(options.getOrDefault(
                        "xsbServiceMasks", "services*.*.quakenet.org").split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).toList();
        replication = new TrustReplication(store, role, masterServer, serviceMasks);
        enforcePolicyAuth = optionBoolean(options, "enforcePolicyAuth", false);
        enforcePolicyIrc = optionBoolean(options, "enforcePolicyIrc", false);
        if (optionBoolean(options, "policyEnabled", false)) {
            int port = optionInteger(options, "policyPort", 5776, 0, 65535);
            policyServer = port == 0 ? null : new TrustPolicyServer(
                    new java.net.InetSocketAddress(option(options, "policyBindAddress", "127.0.0.1"), port),
                    policyCredentials(options), this::checkPolicySocket);
        } else {
            policyServer = null;
        }
    }

    boolean replicationEnabled() {
        return replication.enabled();
    }

    String xsbNick(String serverName) {
        return TrustReplication.xsbNick(serverName);
    }

    @Override
    public synchronized void onMessage(
            ServiceContext context, String sourceNumeric, String sourceNick, String message) {
        networkState = context.networkState();
        localServer = context.serverNumeric();
        P10User actor = networkState.userByNumeric(sourceNumeric).orElse(null);
        if (actor == null) {
            return;
        }
        if (!actor.modes().contains('o')) {
            context.reply(sourceNumeric, "Sorry, this command is only available to IRC operators.");
            return;
        }
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            context.reply(sourceNumeric, "Use HELP to list available commands.");
            return;
        }
        String[] parts = trimmed.split("\\s+", 6);
        String command = parts[0].toUpperCase(Locale.ROOT);
        if ("slave".equals(role) && isTrustDataCommand(command)) {
            reply(context, actor, "Trust data is managed by the configured master server.");
            return;
        }
        switch (command) {
            case "HELP" -> {
                List<ServiceCommandHelp.Command> available = availableCommands(actor);
                if (parts.length == 2) {
                    ServiceCommandHelp.help(context, sourceNumeric, "TrustServ", available, parts[1]);
                } else {
                    ServiceCommandHelp.showCommands(context, sourceNumeric, "TrustServ", available);
                }
            }
            case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(
                    context, sourceNumeric, "TrustServ", availableCommands(actor));
            case "TRUSTGROUPADD" -> addGroup(context, actor, parts);
            case "TRUSTGROUPDEL" -> deleteGroup(context, actor, parts);
            case "TRUSTGROUPMODIFY" -> modifyGroup(context, actor, parts);
            case "TRUSTADD" -> addHost(context, actor, parts);
            case "TRUSTDEL" -> deleteHost(context, actor, parts);
            case "TRUSTHOSTMODIFY" -> modifyHost(context, actor, parts);
            case "TRUSTLIST" -> list(context, actor, parts);
            case "TRUSTSPEW" -> spew(context, actor, parts);
            case "TRUSTLOG" -> showLog(context, actor, parts);
            case "TRUSTLOGGREP" -> grepLog(context, actor, parts);
            case "TRUSTCOMMENT" -> addComment(context, actor, parts);
            case "TRUSTGLINESUGGEST" -> suggestGlines(context, actor, parts);
            case "TRUSTCLEANUP" -> cleanup(context, actor);
            case "TRUSTPOLICYIRC" -> setPolicy(context, actor, parts, true);
            case "TRUSTPOLICYAUTH" -> setPolicy(context, actor, parts, false);
            case "TRUSTSOCKETS" -> listSockets(context, actor);
            case "TRUSTRESYNC" -> resync(context, actor);
            case "TRUSTFORCERESYNC" -> forceResync(context, actor);
            default -> context.reply(sourceNumeric, "Unknown command. Try HELP.");
        }
    }

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        networkState = context.networkState();
        localServer = context.serverNumeric();
        if (event instanceof P10Event.UserIntroduced introduced) {
            P10User user = introduced.user();
            recordUse(context, user);
            if (enforcePolicyIrc && !user.ipAddress().isBlank() && !isServiceServer(user.serverNumeric())) {
                TrustPolicyServer.CheckResult result = checkPolicy(user.ident(), user.ipAddress(), false);
                if (!result.allowed() && result.failure() != TrustPolicyServer.Failure.GROUP_COUNT
                        && !result.message().isBlank()) {
                    String mask = result.failure() == TrustPolicyServer.Failure.IDENT_REQUIRED
                            ? "~*@" + user.ipAddress()
                            : user.nick() + "!" + user.ident() + "@" + user.host();
                    long now = Instant.now().getEpochSecond();
                    context.sendRaw(context.serverNumeric() + " GL * +" + mask + " "
                            + POLICY_GLINE_SECONDS + " " + now + " :" + result.message());
                }
            }
        } else if (event instanceof P10Event.UserRemoved removed) {
            recordUse(context, removed.user());
        }
    }

    @Override
    public synchronized void onTimer(ServiceContext context) {
        networkState = context.networkState();
        replication.onTimer(context);
        long now = Instant.now().getEpochSecond();
        if (!"slave".equals(role) && now >= nextCleanupAt) {
            nextCleanupAt = now + 24 * 3600;
            cleanupExpired(context, null);
        }
    }

    @Override
    public synchronized void close() {
        if (policyServer != null) {
            policyServer.close();
        }
    }

    synchronized void onXsbMessage(ServiceContext context, String sourceNumeric, String message) {
        networkState = context.networkState();
        P10User source = networkState.userByNumeric(sourceNumeric).orElse(null);
        replication.onMessage(context, source, message);
    }

    private synchronized TrustPolicyServer.CheckResult checkPolicy(String username, String address) {
        return checkPolicy(username, address, true);
    }

    private synchronized TrustPolicyServer.CheckResult checkPolicySocket(String username, String address) {
        TrustPolicyServer.CheckResult result = checkPolicy(username, address, true);
        return enforcePolicyAuth || result.allowed()
                ? result
                : new TrustPolicyServer.CheckResult(
                        true, result.message(), result.unthrottle(), result.failure());
    }

    synchronized TrustPolicyServer.CheckResult checkPolicy(
            String username, String address, boolean pendingConnection) {
        String canonicalAddress = TrustCidr.canonicalAddress(address).orElse(null);
        if (canonicalAddress == null || isLoopback(canonicalAddress)) {
            return new TrustPolicyServer.CheckResult(true, "", false);
        }
        List<TrustStore.Host> trustHosts = store.hosts();
        TrustStore.Host host = store.match(canonicalAddress, trustHosts).orElse(null);
        if (host == null) {
            return new TrustPolicyServer.CheckResult(true, "", false);
        }
        TrustStore.Group group = store.group("#" + host.groupId()).orElse(null);
        if (group == null) {
            return new TrustPolicyServer.CheckResult(true, "", false);
        }
        List<P10User> users = networkState == null ? List.of() : networkState.users();
        List<P10User> groupUsers = matchedUsers(group.id(), users, trustHosts);
        long groupCount = groupUsers.size();
        long adjustment = pendingConnection ? 1 : 0;
        if (host.maxPerNode() > 0) {
            long nodeCount = users.stream().filter(user -> !isServiceServer(user.serverNumeric()))
                    .filter(user -> TrustCidr.sameSubnet(canonicalAddress, user.ipAddress(), host.nodeBits()))
                    .count();
            if (nodeCount + adjustment > host.maxPerNode()) {
                return denied(TrustPolicyServer.Failure.NODE_COUNT,
                        "Too many connections from your host (" + canonicalAddress + ") - see "
                                + LIMIT_HELP + " for details.");
            }
        }
        if (group.trustedFor() > 0 && groupCount + adjustment > group.trustedFor()) {
            return denied(TrustPolicyServer.Failure.GROUP_COUNT,
                    "Too many connections from your trust (" + canonicalAddress + ") - see "
                            + LIMIT_HELP + " for details.");
        }
        if ((group.flags() & TrustStore.ENFORCE_IDENT) != 0 && username.startsWith("~")) {
            return denied(TrustPolicyServer.Failure.IDENT_REQUIRED,
                    "IDENTD required from your host (" + canonicalAddress + ") - see "
                            + LIMIT_HELP + " for details.");
        }
        if (group.maxPerIdent() > 0) {
            long identCount = groupUsers.stream()
                    .filter(user -> user.ident().equalsIgnoreCase(username)).count();
            if (identCount + adjustment > group.maxPerIdent()) {
                return denied(TrustPolicyServer.Failure.IDENT_COUNT,
                        "Too many connections from your username (" + username + "@"
                                + canonicalAddress + ") - see " + LIMIT_HELP + " for details.");
            }
        }
        boolean unthrottle = (group.flags() & TrustStore.UNTHROTTLE) != 0;
        String status = group.trustedFor() > 0
                ? "Trust has " + (groupCount + adjustment) + " out of " + group.trustedFor()
                        + " allowed connections."
                : "";
        return new TrustPolicyServer.CheckResult(true, status, unthrottle);
    }

    private void addGroup(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 6) {
            reply(context, actor, "Usage: TRUSTGROUPADD <name> <trustedfor> <maxperident> "
                    + "<enforceident> <contact> [comment]");
            return;
        }
        if (!validGroupName(parts[1])) {
            reply(context, actor, "Invalid trust group name or arguments.");
            return;
        }
        int trustedFor = parseBounded(parts[2], 0, 5000);
        int maxPerIdent = parseBounded(parts[3], 0, 1000);
        if (trustedFor < 0 || maxPerIdent < 0 || !parts[4].matches("[01]")) {
            reply(context, actor, "Invalid limit or enforceident value.");
            return;
        }
        if (!developer(actor) && (trustedFor == 0 || trustedFor > 5000)) {
            reply(context, actor, "You do not have permission to set this trust limit.");
            return;
        }
        String[] contactAndComment = parts[5].split("\\s+", 2);
        String contact = contactAndComment[0];
        String comment = contactAndComment.length > 1 ? contactAndComment[1] : "(no comment)";
        if (!validText(contact, 100) || !validText(comment, 300)) {
            reply(context, actor, "Contact or comment is invalid or too long.");
            return;
        }
        if (store.group(parts[1]).isPresent()) {
            reply(context, actor, "A trust group with that name already exists.");
            return;
        }
        int flags = maxPerIdent > 0 ? TrustStore.RELIABLE_USERNAME : 0;
        if ("1".equals(parts[4])) {
            flags |= TrustStore.ENFORCE_IDENT;
        }
        int id = store.addGroup(parts[1], trustedFor, maxPerIdent, flags,
                "#" + actor.accountName(), contact, comment);
        TrustStore.Group group = store.group("#" + id).orElseThrow();
        store.addLog(group, actor.accountName(), "Created trust group.", now());
        replication.broadcast(context, "traddgroup", TrustReplication.serialize(group));
        reply(context, actor, "Group added.");
    }

    private void deleteGroup(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 2) {
            reply(context, actor, "Usage: TRUSTGROUPDEL <group>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        if (group == null) {
            reply(context, actor, "Couldn't look up trust group.");
            return;
        }
        if ((group.flags() & TrustStore.PROTECTED) != 0 && !developer(actor)) {
            reply(context, actor, "You do not have permission to modify a protected trust group.");
            return;
        }
        if (store.hosts().stream().anyMatch(host -> host.groupId() == group.id())) {
            reply(context, actor, "Delete all hosts before deleting the group.");
            return;
        }
        store.addLog(group, actor.accountName(), "Deleted trust group.", now());
        replication.broadcast(context, "trdelgroup", Integer.toString(group.id()));
        store.deleteGroup(group.id());
        reply(context, actor, "Group deleted.");
    }

    private void modifyGroup(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 4) {
            reply(context, actor, "Usage: TRUSTGROUPMODIFY <group> <field> <value>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        if (group == null) {
            reply(context, actor, "Couldn't look up trust group.");
            return;
        }
        if ((group.flags() & TrustStore.PROTECTED) != 0 && !developer(actor)) {
            reply(context, actor, "You do not have permission to modify a protected trust group.");
            return;
        }
        TrustStore.Group updated;
        try {
            updated = modifiedGroup(group, parts[2].toLowerCase(Locale.ROOT), parts[3], actor);
        } catch (IllegalArgumentException ex) {
            reply(context, actor, "Invalid value for trust group field.");
            return;
        }
        store.updateGroup(updated);
        store.addLog(updated, actor.accountName(), "Modified " + parts[2] + ": " + parts[3], now());
        replication.broadcast(context, "trmodifygroup", TrustReplication.serialize(updated));
        reply(context, actor, "Group modified.");
    }

    private TrustStore.Group modifiedGroup(
            TrustStore.Group group, String field, String value, P10User actor) {
        int trustedFor = group.trustedFor();
        int flags = group.flags();
        int maxPerIdent = group.maxPerIdent();
        long expires = group.expires();
        String contact = group.contact();
        String comment = group.comment();
        switch (field) {
            case "trustedfor" -> {
                trustedFor = parseBoundedRequired(value, 0, 5000, field);
                if (!developer(actor) && trustedFor == 0) {
                    throw new IllegalArgumentException(field);
                }
            }
            case "maxperident" -> maxPerIdent = parseBoundedRequired(value, 0, 1000, field);
            case "enforceident" -> flags = setFlag(flags, TrustStore.ENFORCE_IDENT, value);
            case "reliableusername" -> flags = setFlag(flags, TrustStore.RELIABLE_USERNAME, value);
            case "unthrottle" -> flags = setFlag(flags, TrustStore.UNTHROTTLE, value);
            case "cleanup" -> {
                requireDeveloper(actor);
                flags = "1".equals(value) ? flags & ~TrustStore.NO_CLEANUP
                        : "0".equals(value) ? flags | TrustStore.NO_CLEANUP : throwInvalid();
            }
            case "protected" -> {
                requireDeveloper(actor);
                flags = setFlag(flags, TrustStore.PROTECTED, value);
            }
            case "expires" -> {
                long duration = parseDuration(value);
                expires = duration == 0 ? 0 : Math.addExact(now(), duration);
            }
            case "contact" -> {
                if (!validText(value, 100)) {
                    throw new IllegalArgumentException(field);
                }
                contact = value;
            }
            case "comment" -> {
                if (!validText(value, 300)) {
                    throw new IllegalArgumentException(field);
                }
                comment = value;
            }
            default -> throw new IllegalArgumentException(field);
        }
        return new TrustStore.Group(group.id(), group.name(), trustedFor, flags, maxPerIdent,
                group.maxUsage(), expires, group.lastSeen(), group.lastMaxUserReset(),
                group.createdBy(), contact, comment);
    }

    private void addHost(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 3) {
            reply(context, actor, "Usage: TRUSTADD <group> <IP/CIDR>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        TrustCidr cidr = TrustCidr.parse(parts[2]).orElse(null);
        if (group == null || cidr == null) {
            reply(context, actor, "Invalid trust group or normalized IP/CIDR.");
            return;
        }
        if ((group.flags() & TrustStore.PROTECTED) != 0 && !developer(actor)) {
            reply(context, actor, "You do not have permission to modify a protected trust group.");
            return;
        }
        if (!developer(actor) && cidr.prefixLength() < minimumTrustPrefix(cidr)) {
            reply(context, actor, "You do not have permission to add a subnet this large.");
            return;
        }
        if (store.host(cidr.display()).isPresent()) {
            reply(context, actor, "This host already exists in another group with the same mask.");
            return;
        }
        int defaultNodeBits = Math.min(cidr.prefixLength(), cidr.network().length == 4 ? 32 : 64);
        store.addHost(group.id(), cidr, 0, defaultNodeBits, now());
        TrustStore.Host host = store.host(cidr.display()).orElseThrow();
        store.addLog(group, actor.accountName(), "Added host " + cidr.display() + ".", now());
        replication.broadcast(context, "traddhost", TrustReplication.serialize(host));
        reply(context, actor, "Host added.");
    }

    private void deleteHost(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 3) {
            reply(context, actor, "Usage: TRUSTDEL <group> <IP/CIDR>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        TrustCidr cidr = TrustCidr.parse(parts[2]).orElse(null);
        TrustStore.Host host = cidr == null ? null : store.host(cidr.display()).orElse(null);
        if (group == null || host == null || group.id() != host.groupId()) {
            reply(context, actor, "Host does not belong to the specified group.");
            return;
        }
        if ((group.flags() & TrustStore.PROTECTED) != 0 && !developer(actor)) {
            reply(context, actor, "You do not have permission to modify a protected trust group.");
            return;
        }
        store.addLog(group, actor.accountName(), "Removed host " + cidr.display() + ".", now());
        replication.broadcast(context, "trdelhost", Integer.toString(host.id()));
        store.deleteHost(host.id());
        reply(context, actor, "Host removed.");
    }

    private void modifyHost(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 5) {
            reply(context, actor, "Usage: TRUSTHOSTMODIFY <group> <IP/CIDR> <field> <value>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        TrustCidr cidr = TrustCidr.parse(parts[2]).orElse(null);
        TrustStore.Host host = cidr == null ? null : store.host(cidr.display()).orElse(null);
        if (group == null || host == null || group.id() != host.groupId()) {
            reply(context, actor, "Host does not belong to the specified group.");
            return;
        }
        if ((group.flags() & TrustStore.PROTECTED) != 0 && !developer(actor)) {
            reply(context, actor, "You do not have permission to modify a protected trust group.");
            return;
        }
        int maxPerNode = host.maxPerNode();
        int nodeBits = host.nodeBits();
        try {
            switch (parts[3].toLowerCase(Locale.ROOT)) {
                case "maxpernode" -> maxPerNode = parseBoundedRequired(parts[4], 0, 1000, "maxpernode");
                case "nodebits" -> {
                    nodeBits = parseBoundedRequired(parts[4], 0, cidr.network().length * 8, "nodebits");
                    if (nodeBits < cidr.prefixLength()
                            || (!developer(actor) && nodeBits < minimumNodePrefix(cidr))) {
                        throw new IllegalArgumentException("nodebits");
                    }
                }
                default -> throw new IllegalArgumentException("field");
            }
        } catch (IllegalArgumentException ex) {
            reply(context, actor, "Invalid value for trust host field.");
            return;
        }
        TrustStore.Host updated = new TrustStore.Host(host.id(), host.groupId(), host.cidr(),
                host.maxUsage(), host.lastSeen(), host.created(), maxPerNode, nodeBits);
        store.updateHost(updated);
        store.addLog(group, actor.accountName(), "Modified " + parts[3] + " for host "
                + cidr.display() + ": " + parts[4], now());
        replication.broadcast(context, "trmodifyhost", TrustReplication.serialize(updated));
        reply(context, actor, "Host modified.");
    }

    private void list(ServiceContext context, P10User actor, String[] parts) {
        String selector = parts.length > 1 ? parts[1] : "";
        if ("-v".equalsIgnoreCase(selector) && parts.length > 2) {
            selector = parts[2];
        }
        boolean verbose = "-v".equalsIgnoreCase(parts.length > 1 ? parts[1] : "");
        List<TrustStore.Group> groups = store.groups();
        if (selector.isBlank()) {
            for (TrustStore.Group group : groups) {
                showGroup(context, actor, group, verbose);
            }
            if (groups.isEmpty()) {
                reply(context, actor, "No trust groups configured.");
            }
            return;
        }
        TrustStore.Group group = store.group(selector).orElse(null);
        if (group != null) {
            showGroup(context, actor, group, verbose);
            return;
        }

        TrustCidr target = TrustCidr.parse(selector).orElse(null);
        String address = target == null
                ? TrustCidr.canonicalAddress(selector).orElse(null)
                : target.address();
        TrustStore.Host host = target == null || target.prefixLength() != target.network().length * 8
                ? address == null ? null : store.match(address).orElse(null)
                : store.host(target.display()).orElseGet(
                        () -> address == null ? null : store.match(address).orElse(null));
        if (host != null) {
            store.group("#" + host.groupId())
                    .ifPresentOrElse(
                            matched -> showGroup(context, actor, matched, verbose),
                            () -> reply(context, actor, "No matches found."));
            return;
        }

        String groupPattern = selector;
        List<TrustStore.Group> matches = groups.stream()
                .filter(candidate -> groupPattern.startsWith("&")
                        ? candidate.contact().equalsIgnoreCase("Qwhois" + groupPattern)
                        : globMatches(groupPattern, candidate.name()))
                .limit(51)
                .toList();
        if (matches.isEmpty()) {
            reply(context, actor, "No matches found.");
            return;
        }
        matches.stream().limit(50).forEach(
                matched -> showGroup(context, actor, matched, verbose));
        if (matches.size() > 50) {
            reply(context, actor, "Maximum number of matches reached.");
        }
        reply(context, actor, "End of list.");
    }

    private void showGroup(ServiceContext context, P10User actor, TrustStore.Group group, boolean verbose) {
        List<TrustStore.Host> allHosts = store.hosts();
        long count = onlineUsers(group.id()).size();
        reply(context, actor, group.name() + " (#" + group.id() + "): " + count + "/"
                + (group.trustedFor() == 0 ? "unlimited" : group.trustedFor())
                + " connections, maxperident=" + group.maxPerIdent()
                + ", enforceident=" + flag(group.flags(), TrustStore.ENFORCE_IDENT)
                + ", unthrottle=" + flag(group.flags(), TrustStore.UNTHROTTLE)
                + ", expires=" + group.expires());
        if (verbose) {
            reply(context, actor, "Created by: " + group.createdBy());
            reply(context, actor, "Contact: " + group.contact());
            reply(context, actor, "Comment: " + group.comment());
            reply(context, actor, "Max usage: " + group.maxUsage()
                    + ", last seen: " + group.lastSeen()
                    + ", last max reset: " + group.lastMaxUserReset());
        }
        showHostTree(context, actor, group, allHosts, verbose);
    }

    private void showHostTree(
            ServiceContext context, P10User actor, TrustStore.Group group,
            List<TrustStore.Host> allHosts, boolean verbose) {
        List<TrustStore.Host> groupHosts = allHosts.stream()
                .filter(host -> host.groupId() == group.id())
                .toList();
        if (groupHosts.isEmpty()) {
            return;
        }

        Map<Integer, TrustStore.Host> visible = new LinkedHashMap<>();
        for (TrustStore.Host host : groupHosts) {
            addHostAncestors(visible, host, allHosts);
        }
        if (verbose) {
            for (TrustStore.Host candidate : allHosts) {
                if (groupHosts.stream().anyMatch(host -> isDescendant(host, candidate))) {
                    visible.put(candidate.id(), candidate);
                }
            }
        }

        Map<Integer, TrustStore.Group> groupsById = new HashMap<>();
        store.groups().forEach(candidate -> groupsById.put(candidate.id(), candidate));
        List<TrustStore.Host> ordered = visible.values().stream()
                .sorted(Comparator.comparingInt((TrustStore.Host host) -> host.cidr().prefixLength())
                        .thenComparing(host -> host.cidr().display()))
                .toList();
        Map<Integer, List<TrustStore.Host>> childrenByParent = new HashMap<>();
        List<TrustStore.Host> roots = new ArrayList<>();
        for (TrustStore.Host host : ordered) {
            TrustStore.Host parent = parentHost(host, allHosts).orElse(null);
            if (parent == null || !visible.containsKey(parent.id())) {
                roots.add(host);
            } else {
                childrenByParent.computeIfAbsent(parent.id(), ignored -> new ArrayList<>()).add(host);
            }
        }
        Comparator<TrustStore.Host> hostOrder = Comparator.comparing(host -> host.cidr().display());
        roots.sort(hostOrder);
        childrenByParent.values().forEach(children -> children.sort(hostOrder));
        Set<Integer> hiddenChildren = new HashSet<>();
        if (!verbose) {
            for (TrustStore.Host host : groupHosts) {
                if (allHosts.stream().anyMatch(candidate -> isDescendant(host, candidate))) {
                    hiddenChildren.add(host.id());
                }
            }
        }
        roots.forEach(host -> showHostTreeNode(
                context, actor, group, host, 0, verbose, childrenByParent, hiddenChildren, groupsById));
    }

    private void showHostTreeNode(
            ServiceContext context, P10User actor, TrustStore.Group group, TrustStore.Host host, int depth,
            boolean verbose, Map<Integer, List<TrustStore.Host>> childrenByParent,
            Set<Integer> hiddenChildren,
            Map<Integer, TrustStore.Group> groupsById) {
        String marker = host.groupId() == group.id()
                ? (hiddenChildren.contains(host.id()) ? "*> " : " > ")
                : "   ";
        StringBuilder line = new StringBuilder("  ".repeat(depth))
                .append(marker)
                .append(host.cidr().display())
                .append(" maxpernode=").append(host.maxPerNode())
                .append(" nodebits=").append(host.nodeBits());
        if (verbose) {
            line.append(" maxusage=").append(host.maxUsage())
                    .append(" lastseen=").append(host.lastSeen());
        }
        if (host.groupId() != group.id()) {
            TrustStore.Group hostGroup = groupsById.get(host.groupId());
            line.append(" (group #").append(host.groupId())
                    .append(hostGroup == null ? "" : " " + hostGroup.name())
                    .append(')');
        }
        reply(context, actor, line.toString());
        childrenByParent.getOrDefault(host.id(), List.of()).forEach(child -> showHostTreeNode(
                context, actor, group, child, depth + 1, verbose, childrenByParent,
                hiddenChildren, groupsById));
    }

    private void addHostAncestors(
            Map<Integer, TrustStore.Host> visible, TrustStore.Host host, List<TrustStore.Host> allHosts) {
        TrustStore.Host parent = parentHost(host, allHosts).orElse(null);
        if (parent != null && visible.putIfAbsent(parent.id(), parent) == null) {
            addHostAncestors(visible, parent, allHosts);
        }
        visible.put(host.id(), host);
    }

    private static java.util.Optional<TrustStore.Host> parentHost(
            TrustStore.Host host, List<TrustStore.Host> allHosts) {
        return allHosts.stream()
                .filter(candidate -> candidate.id() != host.id())
                .filter(candidate -> candidate.cidr().network().length == host.cidr().network().length)
                .filter(candidate -> candidate.cidr().prefixLength() < host.cidr().prefixLength())
                .filter(candidate -> candidate.cidr().contains(host.cidr().address()))
                .max(Comparator.comparingInt(candidate -> candidate.cidr().prefixLength()));
    }

    private static boolean isDescendant(TrustStore.Host parent, TrustStore.Host candidate) {
        return candidate.id() != parent.id()
                && candidate.cidr().network().length == parent.cidr().network().length
                && candidate.cidr().prefixLength() > parent.cidr().prefixLength()
                && parent.cidr().contains(candidate.cidr().address());
    }

    private void spew(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 2) {
            reply(context, actor, "Usage: TRUSTSPEW <group>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        if (group == null) {
            reply(context, actor, "Couldn't look up trust group.");
            return;
        }
        List<P10User> users = onlineUsers(group.id());
        users.forEach(user -> reply(context, actor, user.nick() + "!" + user.ident() + "@" + user.ipAddress()));
        reply(context, actor, "Total hits: " + users.size());
    }

    private void showLog(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 2) {
            reply(context, actor, "Usage: TRUSTLOG <group> [limit]");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        if (group == null) {
            reply(context, actor, "Invalid trust group name or ID.");
            return;
        }
        int limit = parts.length > 2 ? parseBounded(parts[2], 1, 1000) : 100;
        if (limit < 1) {
            reply(context, actor, "Limit must be between 1 and 1000.");
            return;
        }
        List<String> rows = store.logs(group.id(), limit);
        rows.forEach(row -> reply(context, actor, row));
        reply(context, actor, "-- End of list.");
    }

    private void grepLog(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 2 || parts[1].length() > 100) {
            reply(context, actor, "Usage: TRUSTLOGGREP <pattern> [limit]");
            return;
        }
        int limit = parts.length > 2 ? parseBounded(parts[2], 1, 1000) : 100;
        if (limit < 1) {
            reply(context, actor, "Limit must be between 1 and 1000.");
            return;
        }
        List<String> rows = store.logsMatching(parts[1], limit);
        rows.forEach(row -> reply(context, actor, row));
        reply(context, actor, "--- Done. Found " + rows.size() + " entries.");
    }

    private void suggestGlines(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 2) {
            reply(context, actor, "Usage: TRUSTGLINESUGGEST <ident-pattern>@<IP/CIDR>");
            return;
        }
        int at = parts[1].indexOf('@');
        if (at < 1 || at == parts[1].length() - 1) {
            reply(context, actor, "Usage: TRUSTGLINESUGGEST <ident-pattern>@<IP/CIDR>");
            return;
        }
        String identPattern = parts[1].substring(0, at);
        TrustCidr cidr = TrustCidr.parse(parts[1].substring(at + 1)).orElse(null);
        if (cidr == null) {
            reply(context, actor, "Invalid CIDR.");
            return;
        }
        List<P10User> matches = networkState.users().stream()
                .filter(user -> cidr.contains(user.ipAddress()))
                .filter(user -> globMatches(identPattern, user.ident()))
                .toList();
        matches.forEach(user -> reply(context, actor,
                user.nick() + "!" + user.ident() + "@" + user.ipAddress()));
        reply(context, actor, "Total hits: " + matches.size());
    }

    private void addComment(ServiceContext context, P10User actor, String[] parts) {
        if (parts.length < 3 || !validText(parts[2], 200)) {
            reply(context, actor, "Usage: TRUSTCOMMENT <group> <comment>");
            return;
        }
        TrustStore.Group group = store.group(parts[1]).orElse(null);
        if (group == null) {
            reply(context, actor, "Invalid trust group name or ID.");
            return;
        }
        store.addLog(group, actor.accountName(), "Comment: " + parts[2], now());
        reply(context, actor, "Comment logged.");
    }

    private void cleanup(ServiceContext context, P10User actor) {
        if (!developer(actor)) {
            reply(context, actor, "This command requires developer privileges.");
            return;
        }
        cleanupExpired(context, actor);
        reply(context, actor, "Done.");
    }

    private void cleanupExpired(ServiceContext context, P10User actor) {
        long now = now();
        List<TrustStore.Group> groups = store.groups();
        int removedHosts = 0;
        int removedGroups = 0;
        for (TrustStore.Group group : groups) {
            if ((group.flags() & TrustStore.NO_CLEANUP) != 0) {
                continue;
            }
            List<TrustStore.Host> hosts = store.hosts().stream()
                    .filter(host -> host.groupId() == group.id()).toList();
            for (TrustStore.Host host : hosts) {
                boolean expired = group.expires() > 0 && group.expires() < now;
                boolean inactive = host.created() < now - CLEANUP_INACTIVE_SECONDS
                        && host.lastSeen() < now - CLEANUP_INACTIVE_SECONDS
                        && !onlineUsers(group.id()).stream().anyMatch(user -> host.cidr().contains(user.ipAddress()));
                if (expired || inactive) {
                    store.addLog(group, actor == null ? "cleanuptrusts" : actor.accountName(),
                            "Removed host " + host.cidr().display()
                                    + (expired ? " because its trust group expired." : " because it was inactive."),
                            now);
                    replication.broadcast(context, "trdelhost", Integer.toString(host.id()));
                    store.deleteHost(host.id());
                    removedHosts++;
                }
            }
            if (store.hosts().stream().noneMatch(host -> host.groupId() == group.id())) {
                store.addLog(group, actor == null ? "cleanuptrusts" : actor.accountName(),
                        "Deleted trust group because it had no hosts left.", now);
                replication.broadcast(context, "trdelgroup", Integer.toString(group.id()));
                store.deleteGroup(group.id());
                removedGroups++;
            }
        }
        if (actor != null && (removedHosts > 0 || removedGroups > 0)) {
            reply(context, actor, "CLEANUPTRUSTS: Removed " + removedHosts
                    + " trust hosts and " + removedGroups + " empty trust groups.");
        }
    }

    private void setPolicy(ServiceContext context, P10User actor, String[] parts, boolean irc) {
        if (!developer(actor)) {
            reply(context, actor, "This command requires developer privileges.");
            return;
        }
        if (parts.length > 1) {
            if (!parts[1].matches("[01]")) {
                reply(context, actor, "Usage: " + (irc ? "TRUSTPOLICYIRC" : "TRUSTPOLICYAUTH") + " [0|1]");
                return;
            }
            if (irc) {
                enforcePolicyIrc = "1".equals(parts[1]);
            } else {
                enforcePolicyAuth = "1".equals(parts[1]);
            }
        }
        boolean enabled = irc ? enforcePolicyIrc : enforcePolicyAuth;
        reply(context, actor, (irc ? "IRC" : "IAuth")
                + " policy enforcement is now " + (enabled ? "enabled." : "disabled."));
    }

    private void listSockets(ServiceContext context, P10User actor) {
        if (!developer(actor)) {
            reply(context, actor, "This command requires developer privileges.");
            return;
        }
        if (policyServer == null) {
            reply(context, actor, "TRUST/IAuth policy listener is disabled.");
            return;
        }
        reply(context, actor, "Server                              Connected for        Accepted        Rejected        Unthrottled");
        policyServer.statuses().forEach(status -> reply(context, actor, status));
        reply(context, actor, "-- End of list.");
    }

    private void resync(ServiceContext context, P10User actor) {
        if (!"slave".equals(role)) {
            reply(context, actor, "This server is not configured as a Trusts slave.");
            return;
        }
        replication.requestResync(context);
        reply(context, actor, "Synchronization request sent.");
    }

    private void forceResync(ServiceContext context, P10User actor) {
        if (!"master".equals(role)) {
            reply(context, actor, "This server is not configured as a Trusts master.");
            return;
        }
        replication.forceResync(context);
        reply(context, actor, "Resynchronization sent.");
    }

    private void recordUse(ServiceContext context, P10User user) {
        if (user.ipAddress().isBlank()) {
            return;
        }
        List<TrustStore.Host> trustHosts = store.hosts();
        TrustStore.Host host = store.match(user.ipAddress(), trustHosts).orElse(null);
        if (host == null) {
            return;
        }
        TrustStore.Group group = store.group("#" + host.groupId()).orElse(null);
        if (group == null) {
            return;
        }
        List<P10User> users = networkState == null ? List.of() : networkState.users();
        int groupCount = (int) matchedUsers(group.id(), users, trustHosts).size();
        long hostCount = users.stream()
                .filter(candidate -> !isServiceServer(candidate.serverNumeric()))
                .filter(candidate -> store.match(candidate.ipAddress(), trustHosts)
                        .map(matched -> matched.id() == host.id())
                        .orElse(false))
                .count();
        store.recordUsage(group, host, groupCount, (int) hostCount, now());
    }

    private List<P10User> onlineUsers(int groupId) {
        List<TrustStore.Host> trustHosts = store.hosts();
        List<P10User> users = networkState == null ? List.of() : networkState.users();
        return matchedUsers(groupId, users, trustHosts);
    }

    private List<P10User> matchedUsers(int groupId, List<P10User> users, List<TrustStore.Host> trustHosts) {
        return users.stream()
                .filter(user -> !isServiceServer(user.serverNumeric()))
                .filter(user -> store.match(user.ipAddress(), trustHosts)
                        .map(host -> host.groupId() == groupId)
                        .orElse(false))
                .toList();
    }

    /**
     * Users of service servers and of this server (e.g. the TrojanScan swarm, whose clients borrow the host and
     * address of a real user) ride on the trust of that user and never count against its limits.
     */
    private boolean isServiceServer(String numeric) {
        if (!localServer.isEmpty() && localServer.equals(numeric)) {
            return true;
        }
        return networkState != null && networkState.serverByNumeric(numeric)
                .map(server -> server.modes().contains('s')).orElse(false);
    }

    private static TrustPolicyServer.CheckResult denied(
            TrustPolicyServer.Failure failure, String message) {
        return new TrustPolicyServer.CheckResult(false, message, false, failure);
    }

    private static int setFlag(int flags, int flag, String value) {
        if ("1".equals(value)) {
            return flags | flag;
        }
        if ("0".equals(value)) {
            return flags & ~flag;
        }
        throw new IllegalArgumentException("Expected 0 or 1");
    }

    private static int throwInvalid() {
        throw new IllegalArgumentException("Invalid flag value");
    }

    private static int minimumTrustPrefix(TrustCidr cidr) {
        return cidr.network().length == 4 ? 20 : 32;
    }

    private static int minimumNodePrefix(TrustCidr cidr) {
        return cidr.network().length == 4 ? 24 : 48;
    }

    private static int parseBounded(String value, int minimum, int maximum) {
        try {
            int parsed = Integer.parseInt(value);
            return parsed < minimum || parsed > maximum ? -1 : parsed;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static int parseBoundedRequired(String value, int minimum, int maximum, String field) {
        int parsed = parseBounded(value, minimum, maximum);
        if (parsed < 0) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return parsed;
    }

    private static long parseDuration(String value) {
        if ("0".equals(value) || "never".equalsIgnoreCase(value)) {
            return 0;
        }
        long number = 0;
        long total = 0;
        boolean hasDigit = false;
        try {
            for (char character : value.toCharArray()) {
                if (Character.isDigit(character)) {
                    number = Math.addExact(Math.multiplyExact(number, 10), character - '0');
                    hasDigit = true;
                    continue;
                }
                long multiplier = switch (character) {
                    case 's' -> 1;
                    case 'm' -> 60;
                    case 'h' -> 3600;
                    case 'd' -> 86400;
                    case 'w' -> 7 * 86400;
                    default -> throw new IllegalArgumentException("Invalid duration");
                };
                if (!hasDigit) {
                    throw new IllegalArgumentException("Invalid duration");
                }
                total = Math.addExact(total, Math.multiplyExact(number, multiplier));
                number = 0;
                hasDigit = false;
            }
            if (hasDigit) {
                total = Math.addExact(total, number);
            }
            if (total > 20L * 365 * 86400) {
                throw new IllegalArgumentException("Duration too long");
            }
            return total;
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("Duration too long", ex);
        }
    }

    private static boolean validGroupName(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]{1,100}")
                && !value.startsWith("#") && !value.matches("\\d+");
    }

    private static boolean validText(String value, int maxLength) {
        return value != null && !value.isBlank() && value.length() <= maxLength
                && value.indexOf(',') < 0
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean isLoopback(String address) {
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    private static String flag(int flags, int flag) {
        return (flags & flag) != 0 ? "1" : "0";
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
        return java.util.regex.Pattern.compile(regex.append('$').toString())
                .matcher(value.toLowerCase(Locale.ROOT)).matches();
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    private List<ServiceCommandHelp.Command> availableCommands(P10User actor) {
        boolean developer = developer(actor);
        return COMMANDS.stream().filter(command -> switch (command.name()) {
            case "TRUSTCLEANUP", "TRUSTPOLICYIRC", "TRUSTPOLICYAUTH", "TRUSTSOCKETS" -> developer;
            case "TRUSTRESYNC" -> "slave".equals(role);
            case "TRUSTFORCERESYNC" -> "master".equals(role);
            default -> !"slave".equals(role) || !isTrustDataCommand(command.name());
        }).toList();
    }

    private boolean developer(P10User actor) {
        return developerAccounts.contains(actor.accountName().toLowerCase(Locale.ROOT));
    }

    private static boolean isTrustDataCommand(String command) {
        return switch (command) {
            case "TRUSTGROUPADD", "TRUSTGROUPDEL", "TRUSTGROUPMODIFY", "TRUSTADD",
                    "TRUSTDEL", "TRUSTHOSTMODIFY", "TRUSTCLEANUP" -> true;
            default -> false;
        };
    }

    private void requireDeveloper(P10User actor) {
        if (!developer(actor)) {
            throw new IllegalArgumentException("Developer privilege required");
        }
    }

    private static String option(Map<String, String> options, String key, String defaultValue) {
        return options.getOrDefault(key, defaultValue);
    }

    private static boolean optionBoolean(Map<String, String> options, String key, boolean defaultValue) {
        String value = options.get(key);
        if (value == null) {
            return defaultValue;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException("Trusts " + key + " must be true or false");
    }

    private static int optionInteger(
            Map<String, String> options, String key, int defaultValue, int minimum, int maximum) {
        String value = options.get(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < minimum || parsed > maximum) {
                throw new IllegalArgumentException("Trusts " + key + " must be between "
                        + minimum + " and " + maximum);
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Trusts " + key + " must be a number", ex);
        }
    }

    private static Map<String, String> policyCredentials(Map<String, String> options) {
        Map<String, String> credentials = new HashMap<>();
        options.forEach((key, value) -> {
            if (key.startsWith("policyServer.")) {
                String serverName = key.substring("policyServer.".length());
                if (serverName.isBlank() || serverName.chars().anyMatch(Character::isWhitespace)
                        || value.isBlank()) {
                    throw new IllegalArgumentException("Invalid Trusts policy server credential");
                }
                credentials.put(serverName, value);
            }
        });
        return Map.copyOf(credentials);
    }

    private static ServiceCommandHelp.Command command(String name, String syntax, String description) {
        return new ServiceCommandHelp.Command(name, syntax, description);
    }

    private static void reply(ServiceContext context, P10User actor, String message) {
        context.reply(actor.numeric(), message);
    }

}
