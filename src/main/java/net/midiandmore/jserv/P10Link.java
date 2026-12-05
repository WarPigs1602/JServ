package net.midiandmore.jserv;

import static net.midiandmore.jserv.P10Numeric.isServerNumeric;
import static net.midiandmore.jserv.P10Numeric.isUserNumeric;

import com.google.re2j.Pattern;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

final class P10Link {
    static final int MAX_SERVICES = 36 * 36 * 36;
    private static final Logger LOG = Logger.getLogger(P10Link.class.getName());
    private static final String P10_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final Set<String> MESSAGE_COMMANDS = Set.of("P", "O", "PRIVMSG", "NOTICE");
    private static final Set<String> CREDENTIAL_COMMANDS = Set.of(
            "AUTH", "LOGIN", "IDENTIFY", "NEWPASS", "HELLO", "CONFIRMPASSWORD");
    private static final Set<String> SENSITIVE_COMMANDS = Set.of(
            "AUTH", "LOGIN", "IDENTIFY", "NEWPASS", "HELLO", "CONFIRMPASSWORD", "PASS", "OPER");

    record ServiceBinding(ServiceDefinition definition, String numeric, P10Service service) {
    }

    private static final long RELAY_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_RELAY_REPLY_LINES = 100;

    private static final class PendingRelay {
        private final String targetNumeric;
        private final String relayNumeric;
        private final String relayNick;
        private final int replyLines;
        private final Pattern replyPattern;
        private final long deadline;
        private final List<String> replies = new ArrayList<>();
        private final CompletableFuture<ApiRelayResult> result = new CompletableFuture<>();

        private PendingRelay(String targetNumeric, String relayNumeric, String relayNick,
                int replyLines, Pattern replyPattern) {
            this.targetNumeric = targetNumeric;
            this.relayNumeric = relayNumeric;
            this.relayNick = relayNick;
            this.replyLines = replyLines;
            this.replyPattern = replyPattern;
            this.deadline = System.nanoTime() + RELAY_TIMEOUT_NANOS;
        }
    }

    private record RelayIdentity(String nick, String numeric) {
    }

    private final Map<String, PendingRelay> pendingRelaysByNick = new HashMap<>();
    private final Map<String, Long> serverPingSentNanos = new HashMap<>();
    private final Map<String, Long> serverLatencyMillis = new HashMap<>();
    private long nextRelayNick = 1;
    private int nextRelayNumeric;
    private long nextServerPingAtMillis;

    private synchronized void notifyTimer() {
        expirePendingRelays();
        if (writer == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now >= nextServerPingAtMillis) {
            try {
                pingServers();
            } catch (IllegalStateException ex) {
                LOG.log(Level.WARNING, "Unable to send P10 server latency probes", ex);
            }
            nextServerPingAtMillis = now + TimeUnit.SECONDS.toMillis(60);
        }
        for (ServiceBinding service : services) {
            try {
                service.service().onTimer(context(service));
            } catch (RuntimeException ex) {
                LOG.log(Level.SEVERE, "Service " + service.definition().nick()
                        + " failed during a timer callback", ex);
            }
        }
    }

    private record Message(String prefix, String command, List<String> parameters) {
    }

    private final AppConfig config;
    private volatile java.util.function.Consumer<P10Event> eventListener;
    private final List<ServiceBinding> services;
    private final boolean debug;
    private final Map<String, ServiceBinding> servicesByNumeric = new HashMap<>();
    private final P10NetworkState networkState = new P10NetworkState();
    private final P10Server localServer;
    private final ScheduledExecutorService serviceTimer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "jserv-service-timer");
        thread.setDaemon(true);
        return thread;
    });
    private volatile PrintWriter writer;
    private boolean servicesJoined;
    private ChannelTimestampStore timestampStore = ChannelTimestampStore.NONE;
    private final Map<String, BurstChannel> burstChannels = new HashMap<>();
    private final Set<String> pendingBurstJoins = new HashSet<>();

    private record BurstMember(ServiceBinding service, char mode) {
    }

    private record BurstChannel(String name, long timestamp, List<BurstMember> members) {
        char modeOf(String numeric) {
            return members.stream().filter(member -> member.service().numeric().equals(numeric))
                    .map(BurstMember::mode).findFirst().orElse('\0');
        }
    }

    P10Link(AppConfig config, List<ServiceBinding> services, boolean debug) {
        this.config = config;
        this.services = List.copyOf(services);
        this.debug = debug;
        this.localServer = new P10Server(config.numeric(), config.serverName(), "", 0,
                Set.of('h', 's', '6', 'n'), config.description(), P10Server.LinkState.LINKED);
        networkState.reset(localServer);
        for (ServiceBinding service : services) {
            servicesByNumeric.put(service.numeric(), service);
        }
        nextRelayNumeric = services.size();
    }

    void setTimestampStore(ChannelTimestampStore timestampStore) {
        this.timestampStore = timestampStore;
    }

    /** Reuses the stored burst timestamp of a channel, creating it on first use. */
    private long burstTimestamp(String channel, long now) {
        java.util.OptionalLong stored = timestampStore.get(channel);
        if (stored.isPresent()) {
            return stored.getAsLong();
        }
        timestampStore.save(channel, now);
        return now;
    }

    private static String channelKey(String channel) {
        return channel.toLowerCase(Locale.ROOT);
    }

    /** Collects the channels the services join in the burst, merging members of shared channels. */
    private void planBursts(long now) {
        burstChannels.clear();
        pendingBurstJoins.clear();
        Map<String, List<BurstMember>> members = new java.util.LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        for (ServiceBinding service : services) {
            Map<String, Character> joins = new java.util.LinkedHashMap<>();
            if (service.definition().joinsServiceChannel()) {
                joins.put(config.serviceChannel(), 'o');
            }
            char mode = service.service().burstChannelMode();
            for (String channel : service.service().burstChannels()) {
                if (validChannelName(channel)) {
                    joins.putIfAbsent(channel, mode);
                }
            }
            joins.forEach((channel, joinMode) -> {
                String key = channelKey(channel);
                names.putIfAbsent(key, channel);
                char resolved = joinMode == 'o' ? serviceOpMode(service.numeric(), 'o') : joinMode;
                List<BurstMember> list = members.computeIfAbsent(key, ignored -> new ArrayList<>());
                if (list.stream().noneMatch(member -> member.service().numeric().equals(service.numeric()))) {
                    list.add(new BurstMember(service, resolved));
                }
            });
        }
        members.forEach((key, list) -> {
            // Members without a status come first because a mode applies to all following members.
            List<BurstMember> ordered = new ArrayList<>(list);
            ordered.sort(java.util.Comparator.comparingInt(member -> member.mode() == '\0' ? 0 : 1));
            BurstChannel burst = new BurstChannel(names.get(key), burstTimestamp(names.get(key), now), ordered);
            burstChannels.put(key, burst);
            ordered.forEach(member -> pendingBurstJoins.add(member.service().numeric() + " " + key));
        });
    }

    private void sendBursts() {
        for (BurstChannel burst : burstChannels.values()) {
            StringBuilder members = new StringBuilder();
            char previous = '\0';
            for (BurstMember member : burst.members()) {
                if (members.length() > 0) {
                    members.append(',');
                }
                members.append(member.service().numeric());
                if (member.mode() != '\0' && member.mode() != previous) {
                    members.append(':').append(member.mode());
                    previous = member.mode();
                }
            }
            send("%s B %s %d + %s", config.numeric(), burst.name(), burst.timestamp(), members);
        }
    }

    /** Returns the burst plan when this service's join was already sent in the burst. */
    private synchronized BurstChannel consumeBurstJoin(String numeric, String channel) {
        String key = channelKey(channel);
        return pendingBurstJoins.remove(numeric + " " + key) ? burstChannels.get(key) : null;
    }

    P10NetworkState networkState() {
        return networkState;
    }

    void sendApiMessage(String sourceServiceNick, String target, String message, boolean notice) {
        ServiceBinding source = services.stream()
                .filter(service -> service.definition().nick().equalsIgnoreCase(sourceServiceNick))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown API relay service"));
        if (target == null || target.isBlank() || message == null || message.isBlank()
                || message.length() > 400
                || target.chars().anyMatch(character -> Character.isWhitespace(character)
                        || Character.isISOControl(character) || character == ',' || character == ':')
                || message.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid API relay message");
        }

        boolean channel = target.startsWith("#") || target.startsWith("+");
        if (channel) {
            if (!validChannelName(target)
                    || networkState.channel(target)
                            .filter(current -> current.memberNumerics().contains(source.numeric()))
                            .isEmpty()) {
                throw new IllegalArgumentException("Relay service is not on the target channel");
            }
        } else if (networkState.userByNick(target).isEmpty()) {
            throw new IllegalArgumentException("Relay target is not online");
        }

        String command = notice ? "O" : "P";
        String line = source.numeric() + " " + command + " " + target + " :" + message;
        if (line.getBytes(StandardCharsets.UTF_8).length > 510) {
            throw new IllegalArgumentException("API relay message is too long for P10");
        }
        send("%s %s %s :%s", source.numeric(), command, target, message);
    }

    ApiRelayResult sendApiRelay(String sourceServiceNick, String targetNick, List<String> messages,
            int replyLines, String replyPattern) {
        PendingRelay pending;
        synchronized (this) {
            ServiceBinding source = services.stream()
                    .filter(service -> service.definition().nick().equalsIgnoreCase(sourceServiceNick))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown API relay service"));
            P10User target = networkState.userByNick(targetNick)
                    .orElseThrow(() -> new IllegalArgumentException("Relay target is not online"));
            if (target.serverNumeric().equals(config.numeric())) {
                throw new IllegalArgumentException("Relay cannot target a local user");
            }
            if (messages == null || messages.isEmpty() || messages.size() > 10
                    || replyLines < 0 || replyLines > 100
                    || (replyLines == 0) == (replyPattern == null || replyPattern.isEmpty())) {
                throw new IllegalArgumentException("Invalid API relay mode");
            }
            Pattern pattern = replyLines == 0
                    ? Pattern.compile(replyPattern, Pattern.CASE_INSENSITIVE) : null;
            for (String message : messages) {
                if (message == null || message.isBlank() || message.length() > 400
                        || message.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Invalid API relay message");
                }
                String line = source.numeric() + " P " + target.nick() + " :" + message;
                if (line.getBytes(StandardCharsets.UTF_8).length > 510) {
                    throw new IllegalArgumentException("API relay message is too long for P10");
                }
            }
            RelayIdentity identity = allocateRelayIdentity();
            long now = System.currentTimeMillis() / 1000;
            send("%s N %s 2 %d %s %s +i - %s U]AEB %s :%s",
                    config.numeric(), identity.nick(), now, source.definition().ident(), config.serverName(),
                    source.definition().account(), identity.numeric(),
                    "Temporary JServ API relay user");
            notifyEvents(networkState.introduceUser(new P10User(
                    identity.numeric(), identity.nick(), source.definition().ident(), config.serverName(),
                    config.numeric(), now, modes("+i"), "Temporary JServ API relay user",
                    source.definition().account(), now, 0, 0, "", "", "", Set.of())));
            pending = new PendingRelay(target.numeric(), identity.numeric(), identity.nick(), replyLines, pattern);
            pendingRelaysByNick.put(identity.nick().toLowerCase(Locale.ROOT), pending);
            try {
                for (String message : messages) {
                    send("%s P %s :%s", identity.numeric(), target.nick(), message);
                }
            } catch (RuntimeException ex) {
                completePendingRelay(pending, "send_failed");
                throw ex;
            }
        }

        try {
            return pending.result.get(12, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            synchronized (this) {
                completePendingRelay(pending, "cancelled");
            }
            throw new IllegalStateException("API relay was interrupted", ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException("API relay failed", ex.getCause());
        } catch (java.util.concurrent.TimeoutException ex) {
            synchronized (this) {
                completePendingRelay(pending, "timeout");
                return pending.result.join();
            }
        }
    }

    String apiServerNumeric() {
        return config.numeric();
    }

    java.util.Optional<String> apiServiceNumeric(String nick) {
        return services.stream()
                .filter(service -> service.definition().nick().equalsIgnoreCase(nick))
                .map(ServiceBinding::numeric)
                .findFirst();
    }

    /** Sends a pre-validated P10 line built from a configured API command template. */
    void sendApiLine(String line) {
        if (line == null || line.isBlank() || line.chars().anyMatch(
                character -> character == '\r' || character == '\n' || character == 0)
                || line.getBytes(StandardCharsets.UTF_8).length > 510) {
            throw new IllegalArgumentException("Invalid P10 API line");
        }
        send("%s", line);
    }

    /** All functions of a service: the generic ones plus those the service itself provides. */
    List<ApiFunction> apiFunctions(String serviceNick) {
        ServiceBinding binding = services.stream()
                .filter(service -> service.definition().nick().equalsIgnoreCase(serviceNick))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown service"));
        List<ApiFunction> functions = new ArrayList<>(genericApiFunctions(binding));
        for (ApiFunction function : binding.service().apiFunctions()) {
            if (functions.stream().noneMatch(existing -> existing.name().equals(function.name()))) {
                functions.add(function);
            }
        }
        return List.copyOf(functions);
    }

    /** Runs one API function; not synchronized because relays wait for replies. */
    JsonObject callApiFunction(String serviceNick, String functionName, Map<String, List<String>> arguments) {
        ServiceBinding binding = services.stream()
                .filter(service -> service.definition().nick().equalsIgnoreCase(serviceNick))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown service"));
        ApiFunction function = apiFunctions(serviceNick).stream()
                .filter(candidate -> candidate.name().equals(functionName))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown function"));
        return function.invoker().invoke(context(binding), arguments);
    }

    private List<ApiFunction> genericApiFunctions(ServiceBinding binding) {
        ApiFunction.Param channel = ApiFunction.Param.required("channel", "Channel name");
        ApiFunction.Param target = ApiFunction.Param.required("target", "Nick of an online user");
        return List.of(
                new ApiFunction("info", "Describe the service.", List.of(), (context, args) ->
                        Json.createObjectBuilder()
                                .add("nick", binding.definition().nick())
                                .add("type", binding.definition().type())
                                .add("numeric", binding.numeric()).build()),
                new ApiFunction("message", "Send a private message to a user or a channel the service is on.",
                        List.of(ApiFunction.Param.required("target", "Nick or channel"),
                                ApiFunction.Param.required("message", "Message text, at most 400 characters")),
                        (context, args) -> sent(binding, args, false)),
                new ApiFunction("notice", "Send a notice to a user or a channel the service is on.",
                        List.of(ApiFunction.Param.required("target", "Nick or channel"),
                                ApiFunction.Param.required("message", "Message text, at most 400 characters")),
                        (context, args) -> sent(binding, args, true)),
                new ApiFunction("join", "Let the service join a channel.", List.of(channel),
                        (context, args) -> {
                            context.joinChannel(single(args, "channel"));
                            return done();
                        }),
                new ApiFunction("part", "Let the service leave a channel.",
                        List.of(channel, ApiFunction.Param.optional("reason", "Part reason")),
                        (context, args) -> {
                            context.partChannel(single(args, "channel"), optionalText(args, "reason"));
                            return done();
                        }),
                new ApiFunction("kick", "Kick a user from a channel.",
                        List.of(channel, target, ApiFunction.Param.required("reason", "Kick reason")),
                        (context, args) -> {
                            context.kickUser(single(args, "channel"), userNumeric(args, "target"),
                                    single(args, "reason"));
                            return done();
                        }),
                new ApiFunction("invite", "Invite a user to a channel.", List.of(channel, target),
                        (context, args) -> {
                            context.inviteUser(single(args, "channel"), userNumeric(args, "target"));
                            return done();
                        }),
                new ApiFunction("topic", "Set a channel topic.",
                        List.of(channel, ApiFunction.Param.required("topic", "New topic")),
                        (context, args) -> {
                            context.setChannelTopic(single(args, "channel"), single(args, "topic"));
                            return done();
                        }),
                new ApiFunction("modes", "Change channel modes.",
                        List.of(channel, ApiFunction.Param.required("modes", "Mode change such as +m"),
                                new ApiFunction.Param("arguments", "Mode arguments", false, true)),
                        (context, args) -> {
                            context.setChannelModes(single(args, "channel"), single(args, "modes"),
                                    args.getOrDefault("arguments", List.of()));
                            return done();
                        }),
                new ApiFunction("kill", "Disconnect a user from the network.",
                        List.of(target, ApiFunction.Param.required("reason", "Kill reason")),
                        (context, args) -> {
                            context.killUser(userNumeric(args, "target"), single(args, "reason"));
                            return done();
                        }),
                new ApiFunction("relay", "Send messages to a remote user and collect the replies.",
                        List.of(target, ApiFunction.Param.requiredList("messages", "One to ten lines"),
                                ApiFunction.Param.required("mode", "lines or regex"),
                                ApiFunction.Param.optional("lines", "Reply count 1-100 for mode lines"),
                                ApiFunction.Param.optional("pattern",
                                        "Case-insensitive start-anchored regex for mode regex")),
                        (context, args) -> relayFunction(binding, args)));
    }

    private JsonObject sent(ServiceBinding binding, Map<String, List<String>> args, boolean notice) {
        sendApiMessage(binding.definition().nick(), single(args, "target"), single(args, "message"), notice);
        return done();
    }

    private JsonObject relayFunction(ServiceBinding binding, Map<String, List<String>> args) {
        String mode = single(args, "mode").toLowerCase(Locale.ROOT);
        int lines = 0;
        String pattern = "";
        if ("lines".equals(mode)) {
            try {
                lines = Integer.parseInt(single(args, "lines"));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("lines must be a number");
            }
            if (lines < 1 || lines > 100) {
                throw new IllegalArgumentException("lines must be between 1 and 100");
            }
        } else if ("regex".equals(mode)) {
            pattern = single(args, "pattern");
            if (pattern.length() > 128) {
                throw new IllegalArgumentException("pattern is too long");
            }
            try {
                Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
            } catch (com.google.re2j.PatternSyntaxException ex) {
                throw new IllegalArgumentException("pattern is not a valid regular expression");
            }
        } else {
            throw new IllegalArgumentException("mode must be lines or regex");
        }
        ApiRelayResult result = sendApiRelay(binding.definition().nick(), single(args, "target"),
                args.get("messages"), lines, pattern);
        JsonArrayBuilder replies = Json.createArrayBuilder();
        result.replies().forEach(replies::add);
        return Json.createObjectBuilder().add("status", result.status()).add("replies", replies).build();
    }

    private String userNumeric(Map<String, List<String>> args, String name) {
        return networkState.userByNick(single(args, name))
                .map(P10User::numeric)
                .orElseThrow(() -> new IllegalArgumentException(name + " is not online"));
    }

    private static String single(Map<String, List<String>> args, String name) {
        List<String> values = args.get(name);
        if (values == null || values.size() != 1 || values.get(0).isBlank()
                || values.get(0).chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(name + " is required and must be a single line");
        }
        return values.get(0);
    }

    private static String optionalText(Map<String, List<String>> args, String name) {
        return args.containsKey(name) ? single(args, name) : "";
    }

    private static JsonObject done() {
        return Json.createObjectBuilder().add("done", true).build();
    }

    private void observeRelayEvent(P10Event event) {
        if (event instanceof P10Event.MessageReceived message) {
            PendingRelay pending = pendingRelaysByNick.get(message.target().toLowerCase(Locale.ROOT));
            if (pending == null || !pending.targetNumeric.equals(message.sourceNumeric())) {
                return;
            }
            pending.replies.add(message.message());
            boolean complete = pending.replyLines > 0
                    ? pending.replies.size() >= pending.replyLines
                    : pending.replyPattern.matcher(message.message()).lookingAt();
            if (complete) {
                completePendingRelay(pending, "complete");
            } else if (pending.replies.size() >= MAX_RELAY_REPLY_LINES) {
                completePendingRelay(pending, "reply_limit");
            }
        } else if (event instanceof P10Event.UserRemoved removed) {
            for (PendingRelay pending : List.copyOf(pendingRelaysByNick.values())) {
                if (pending.targetNumeric.equals(removed.user().numeric())) {
                    completePendingRelay(pending, "target_left");
                }
            }
        }
    }

    private void expirePendingRelays() {
        long now = System.nanoTime();
        for (PendingRelay pending : List.copyOf(pendingRelaysByNick.values())) {
            if (now >= pending.deadline) {
                completePendingRelay(pending, "timeout");
            }
        }
    }

    private void finishPendingRelays(String status) {
        for (PendingRelay pending : List.copyOf(pendingRelaysByNick.values())) {
            completePendingRelay(pending, status);
        }
    }

    private void completePendingRelay(PendingRelay pending, String status) {
        if (pendingRelaysByNick.remove(pending.relayNick.toLowerCase(Locale.ROOT), pending)) {
            try {
                if (writer != null) {
                    send("%s Q :API relay %s", pending.relayNumeric, status);
                    notifyEvent(networkState.removeUser(pending.relayNumeric, "API relay " + status));
                }
            } finally {
                pending.result.complete(new ApiRelayResult(status, pending.replies));
            }
        }
    }

    private RelayIdentity allocateRelayIdentity() {
        if (nextRelayNumeric >= MAX_SERVICES && services.size() >= MAX_SERVICES) {
            throw new IllegalStateException("No P10 user numeric is available for API relay");
        }
        for (int attempt = 0; attempt < 1000; attempt++) {
            String nick = "JServR" + Long.toString(nextRelayNick++, 36);
            if (networkState.userByNick(nick).isPresent()) {
                continue;
            }
            for (int numericAttempt = 0; numericAttempt < MAX_SERVICES - services.size(); numericAttempt++) {
                int index = nextRelayNumeric++;
                if (nextRelayNumeric >= MAX_SERVICES) {
                    nextRelayNumeric = services.size();
                }
                String numeric = serviceNumeric(config.numeric(), index);
                if (networkState.userByNumeric(numeric).isEmpty()) {
                    return new RelayIdentity(nick, numeric);
                }
            }
            throw new IllegalStateException("No P10 user numeric is available for API relay");
        }
        throw new IllegalStateException("Unable to allocate a unique API relay nickname");
    }

    void run() throws InterruptedException {
        serviceTimer.scheduleAtFixedRate(this::notifyTimer, 1, 1, TimeUnit.SECONDS);
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    connect();
                } catch (IOException | IllegalStateException ex) {
                    LOG.log(Level.WARNING, "P10 connection disconnected", ex);
                }
                if (!Thread.currentThread().isInterrupted()) {
                    TimeUnit.SECONDS.sleep(10);
                }
            }
        } finally {
            serviceTimer.shutdownNow();
            for (ServiceBinding service : services) {
                try {
                    service.service().close();
                } catch (RuntimeException ex) {
                    LOG.log(Level.SEVERE, "Service " + service.definition().nick()
                            + " failed to shut down", ex);
                }
            }
        }
    }

    private void handleServer(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() < 8 || parameters.get(5).length() < 2) {
            return;
        }
        String numeric = parameters.get(5).substring(0, 2);
        if (!isServerNumeric(numeric)) {
            return;
        }
        String parentNumeric = isServerNumeric(message.prefix()) ? message.prefix() : config.numeric();
        P10Server.LinkState linkState = parameters.get(4).startsWith("J")
                ? P10Server.LinkState.LINKING
                : P10Server.LinkState.PARTIAL_LINKING;
        P10Server server = new P10Server(numeric, parameters.get(0), parentNumeric,
                parseTimestamp(parameters.get(3)), modes(parameters.get(6)),
                parameters.get(parameters.size() - 1), linkState);
        if (networkState.introduceServer(server) == null) {
            LOG.warning("Ignoring duplicate P10 server introduction: " + server.name());
            return;
        }
        serverPingSentNanos.remove(server.numeric());
        serverLatencyMillis.remove(server.numeric());
        notifyEvent(new P10Event.ServerIntroduced(server));
    }

    private void handleServerQuit(Message message) throws IOException {
        if (message.parameters().isEmpty()) {
            return;
        }
        P10Server server = networkState.serverByName(message.parameters().get(0)).orElse(null);
        if (server == null) {
            LOG.warning("Ignoring P10 server quit for unknown server: " + message.parameters().get(0));
            return;
        }
        if (server.parentNumeric().equals(config.numeric())) {
            throw new IOException("P10 uplink quit: " + parameter(message, 1));
        }
        for (P10Event event : networkState.removeServerTree(server.numeric(), parameter(message, 1))) {
            if (event instanceof P10Event.ServerRemoved removed) {
                serverPingSentNanos.remove(removed.server().numeric());
                serverLatencyMillis.remove(removed.server().numeric());
            }
            notifyEvent(event);
        }
    }

    private void handleJupe(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() < 5) {
            LOG.warning("Ignoring malformed P10 JU command");
            return;
        }
        String flaggedServer = parameters.get(1);
        if (flaggedServer.length() < 2
                || (flaggedServer.charAt(0) != '+' && flaggedServer.charAt(0) != '-')) {
            LOG.warning("Ignoring P10 JU command with invalid server status");
            return;
        }
        try {
            long duration = Long.parseLong(parameters.get(2));
            long modified = Long.parseLong(parameters.get(3));
            if (duration <= 0 || duration > JupeStore.MAX_DURATION_SECONDS || modified <= 0) {
                LOG.warning("Ignoring P10 JU command with invalid duration or timestamp");
                return;
            }
            notifyEvent(new P10Event.ServerJupeReceived(
                    flaggedServer.substring(1), parameters.get(4), duration, modified,
                    flaggedServer.charAt(0) == '+'));
        } catch (NumberFormatException ignored) {
            LOG.warning("Ignoring P10 JU command with invalid timestamps");
        }
    }

    private void handleRoutePong(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() == 5 && "RP".equals(parameters.get(parameters.size() - 1))) {
            recordServerPong(message.prefix());
            return;
        }
        if (parameters.size() >= 4 && "RP".equals(parameters.get(parameters.size() - 1))) {
            P10Server server = networkState.serverByName(parameters.get(1)).orElse(null);
            if (server != null) {
                recordServerPong(server.numeric());
            }
        }
    }

    private void recordServerPong(String serverNumeric) {
        Long sent = serverPingSentNanos.remove(serverNumeric);
        if (sent != null) {
            serverLatencyMillis.put(serverNumeric,
                    Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent)));
        }
    }

    synchronized void pingServers() {
        if (writer == null || services.isEmpty()) {
            return;
        }
        long nowNanos = System.nanoTime();
        long staleAfter = TimeUnit.MINUTES.toNanos(2);
        List<P10Server> servers = networkState.servers();
        Set<String> liveServers = servers.stream().map(P10Server::numeric)
                .collect(java.util.stream.Collectors.toSet());
        serverPingSentNanos.keySet().retainAll(liveServers);
        serverLatencyMillis.keySet().retainAll(liveServers);
        serverPingSentNanos.entrySet().removeIf(entry -> nowNanos - entry.getValue() > staleAfter);
        for (P10Server server : servers) {
            if (server.linkState() != P10Server.LinkState.LINKED
                    || server.numeric().equals(config.numeric())
                    || server.parentNumeric().isEmpty()
                    || serverPingSentNanos.containsKey(server.numeric())) {
                continue;
            }
            long sent = System.nanoTime();
            if (server.parentNumeric().equals(config.numeric())) {
                long milliseconds = System.currentTimeMillis();
                send("%s RI %s %s %d %d :RP", config.numeric(), server.numeric(),
                        services.get(0).numeric(), milliseconds / 1000, (milliseconds % 1000) * 1000);
            } else {
                send("%s RI %s %s :RP", services.get(0).numeric(), server.name(), server.parentNumeric());
            }
            serverPingSentNanos.put(server.numeric(), sent);
        }
    }

    synchronized OptionalLong serverLatencyMs(String serverNumeric) {
        Long latency = serverLatencyMillis.get(serverNumeric);
        return latency == null ? OptionalLong.empty() : OptionalLong.of(latency);
    }

    static String serviceNumeric(String serverNumeric, int index) {
        if (index < 0 || index >= MAX_SERVICES) {
            throw new IllegalArgumentException("Service numeric index is out of range");
        }
        char[] suffix = new char[3];
        int value = index;
        for (int position = suffix.length - 1; position >= 0; position--) {
            suffix[position] = P10_ALPHABET.charAt(value % P10_ALPHABET.length());
            value /= P10_ALPHABET.length();
        }
        return serverNumeric + new String(suffix);
    }

    void connect() throws IOException {
        try (Socket socket = new Socket(config.host(), config.port());
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            writer = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8);
            servicesJoined = false;
            networkState.reset(localServer);
            register();
            String line;
            while ((line = reader.readLine()) != null) {
                debugLine("<<", line);
                handle(line);
            }
            throw new IOException("P10 server closed the connection");
        } finally {
            synchronized (this) {
                writer = null;
                finishPendingRelays("disconnected");
                networkState.reset(localServer);
                serverPingSentNanos.clear();
                serverLatencyMillis.clear();
                nextServerPingAtMillis = 0;
            }
        }
    }

    private synchronized void register() throws IOException {
        long now = System.currentTimeMillis() / 1000;
        send("PASS :%s", config.password());
        send("SERVER %s 2 %d %d J10 %s]]] +hs6n :%s", config.serverName(), now, now,
                config.numeric(), config.description());
        for (ServiceBinding service : services) {
            ServiceDefinition definition = service.definition();
            String userModes = serviceUserModes(definition);
            send("%s N %s 2 %d %s %s +%s - %s U]AEB %s :%s",
                    config.numeric(), definition.nick(), now, definition.ident(), config.serverName(),
                    userModes, definition.account(), service.numeric(), definition.description());
            // The uplink never echoes our own users, so track them locally for lookups and joins.
            networkState.introduceUser(new P10User(service.numeric(), definition.nick(), definition.ident(),
                    config.serverName(), config.numeric(), now, modes("+" + userModes),
                    definition.description(), definition.account(), now, 0, 0, "", "", "", Set.of()));
        }
        planBursts(now);
        sendBursts();
        send("%s EB", config.numeric());
        checkWriter();
    }

    synchronized void handle(String line) throws IOException {
        Message message = parse(line);
        if (message == null) {
            return;
        }
        if ("G".equals(message.command()) || "PING".equals(message.command())) {
            String target = message.parameters().isEmpty()
                    ? config.serverName()
                    : message.parameters().get(0);
            String payload = message.parameters().size() < 2
                    ? target
                    : String.join(" ", message.parameters().subList(1, message.parameters().size()));
            send("%s Z %s :%s", config.numeric(), target, payload);
            return;
        }
        if ("SERVER".equals(message.command()) || "S".equals(message.command())) {
            handleServer(message);
        } else if ("N".equals(message.command())) {
            handleNick(message);
        } else if ("AC".equals(message.command())) {
            handleAccount(message);
        } else if ("EB".equals(message.command())) {
            notifyEvents(networkState.markServerLinked(message.prefix()));
            send("%s EA", config.numeric());
            trackServiceChannelMembership();
            restoreSavedTopics();
        } else if ("SQ".equals(message.command())) {
            handleServerQuit(message);
        } else if ("JU".equals(message.command())) {
            handleJupe(message);
        } else if ("RO".equals(message.command())) {
            handleRoutePong(message);
        } else if ("Q".equals(message.command())) {
            notifyEvent(networkState.removeUser(message.prefix(), parameter(message, 0)));
        } else if ("D".equals(message.command()) && !message.parameters().isEmpty()) {
            notifyEvent(networkState.removeUser(message.parameters().get(0), parameter(message, 1)));
        } else if ("J".equals(message.command())) {
            handleJoin(message);
        } else if ("C".equals(message.command())) {
            handleCreate(message);
        } else if ("B".equals(message.command())) {
            handleChannelBurst(message);
        } else if ("L".equals(message.command())) {
            handlePart(message);
        } else if ("M".equals(message.command())) {
            handleUserMode(message);
        } else if ("A".equals(message.command())) {
            notifyEvent(networkState.changeUserAway(message.prefix(), parameter(message, 0)));
        } else if ("CA".equals(message.command())) {
            notifyEvent(networkState.addCloakTarget(message.prefix(), parameter(message, 0)));
        } else if ("CU".equals(message.command())) {
            notifyEvent(networkState.clearCloakTargets(message.prefix()));
        } else if ("OM".equals(message.command())) {
            handleChannelMode(message);
        } else if ("CM".equals(message.command())) {
            handleChannelClearMode(message);
        } else if ("T".equals(message.command())) {
            handleTopic(message);
        } else if ("K".equals(message.command())) {
            handleKick(message);
        } else if ("P".equals(message.command())) {
            dispatchMessage(message, false);
        } else if ("O".equals(message.command())) {
            dispatchMessage(message, true);
        } else {
            notifyEvent(new P10Event.UnhandledCommand(message.prefix(), message.command(), message.parameters()));
        }
    }

    private void handleNick(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() == 2 && isUserNumeric(message.prefix())) {
            notifyEvents(networkState.renameUser(
                    message.prefix(), parameters.get(0), parseTimestamp(parameters.get(1))));
            return;
        }
        if (parameters.size() < 9 || !isUserNumeric(parameters.get(parameters.size() - 2))) {
            return;
        }
        Set<Character> userModes = modes(parameters.get(5));
        String accountName = "";
        long accountTimestamp = 0;
        long accountId = 0;
        long accountFlags = 0;
        String setIdent = "";
        String setHost = "";
        int optionalIndex = 6;
        P10Server sourceServer = networkState.serverByNumeric(message.prefix()).orElse(null);
        if (userModes.contains('o') && sourceServer != null && sourceServer.modes().contains('n')) {
            optionalIndex++;
        }
        if (userModes.contains('r') && optionalIndex < parameters.size() - 3) {
            String[] account = parameters.get(optionalIndex++).split(":", 4);
            accountName = account[0];
            if (account.length > 1) {
                accountTimestamp = parseTimestamp(account[1]);
            }
            if (account.length > 2) {
                accountId = parseTimestamp(account[2]);
            }
            if (account.length > 3) {
                accountFlags = parseTimestamp(account[3]);
            }
        }
        if (userModes.contains('h') && optionalIndex < parameters.size() - 3) {
            String setHostValue = parameters.get(optionalIndex);
            String[] hostParts = setHostValue.split("@", 2);
            if (hostParts.length == 2) {
                setIdent = hostParts[0];
                setHost = hostParts[1];
            } else {
                setHost = setHostValue;
            }
        }
        P10User user = new P10User(parameters.get(parameters.size() - 2), parameters.get(0),
                parameters.get(3), parameters.get(4), message.prefix(), parseTimestamp(parameters.get(2)),
                userModes, parameters.get(parameters.size() - 1), accountName, accountTimestamp,
                accountId, accountFlags, "", setIdent, setHost, Set.of(),
                TrustCidr.decodeP10(parameters.get(parameters.size() - 3)).orElse(""));
        notifyEvents(networkState.introduceUser(user));
    }

    private void handleJoin(Message message) {
        if (message.parameters().isEmpty()) {
            return;
        }
        String channels = message.parameters().get(0);
        if ("0".equals(channels)) {
            for (P10Event event : networkState.partAllChannels(message.prefix(), "")) {
                notifyEvent(event);
            }
            return;
        }
        long timestamp = message.parameters().size() > 1
                ? parseTimestamp(message.parameters().get(1))
                : 0;
        for (String channel : channels.split(",")) {
            if (!channel.isBlank()) {
                notifyEvent(networkState.joinChannel(message.prefix(), channel, timestamp));
            }
        }
    }

    private void handleAccount(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() < 4 || !isUserNumeric(parameters.get(0))) {
            return;
        }
        notifyEvent(networkState.changeUserAccount(parameters.get(0), parameters.get(1),
                parseTimestamp(parameters.get(2)), parseTimestamp(parameters.get(3)),
                parameters.size() > 4 ? parseTimestamp(parameters.get(4)) : 0));
    }

    private void handleCreate(Message message) {
        if (message.parameters().size() >= 2) {
            notifyEvent(networkState.createChannel(message.prefix(), message.parameters().get(0),
                    parseTimestamp(message.parameters().get(1))));
        }
    }

    private void handleChannelBurst(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() < 2) {
            return;
        }
        String burstKey = channelKey(parameters.get(0));
        if (burstChannels.containsKey(burstKey)) {
            String channelName = burstChannels.get(burstKey).name();
            long incoming = parseTimestamp(parameters.get(1));
            java.util.OptionalLong stored = timestampStore.get(channelName);
            if (incoming > 0 && (stored.isEmpty() || incoming < stored.getAsLong())) {
                timestampStore.save(channelName, incoming);
            }
        }
        notifyEvent(networkState.applyChannelBurst(message.prefix(), parameters.get(0),
                parseTimestamp(parameters.get(1)), parameters.subList(2, parameters.size())));
    }

    private void handlePart(Message message) {
        if (message.parameters().isEmpty()) {
            return;
        }
        String reason = parameter(message, 1);
        for (String channel : message.parameters().get(0).split(",")) {
            if (!channel.isBlank()) {
                notifyEvent(networkState.partChannel(message.prefix(), channel, reason));
            }
        }
    }

    private void handleUserMode(Message message) {
        if (message.parameters().isEmpty()) {
            return;
        }
        String target = message.parameters().get(0);
        if (target.startsWith("#") || target.startsWith("+")) {
            handleChannelMode(message);
            return;
        }
        String numeric;
        if (isUserNumeric(target)) {
            numeric = target;
        } else {
            P10User targetUser = networkState.userByNick(target).orElse(null);
            if (targetUser != null) {
                numeric = targetUser.numeric();
            } else {
                P10User sourceUser = networkState.userByNumeric(message.prefix()).orElse(null);
                if (sourceUser == null || !sourceUser.nick().equalsIgnoreCase(target)) {
                    return;
                }
                numeric = sourceUser.numeric();
            }
        }
        notifyEvent(networkState.changeUserModes(numeric, parameter(message, 1),
                message.parameters().subList(Math.min(2, message.parameters().size()),
                        message.parameters().size())));
    }

    private void handleChannelMode(Message message) {
        if (message.parameters().size() < 2
                || !(message.parameters().get(0).startsWith("#") || message.parameters().get(0).startsWith("+"))) {
            return;
        }
        notifyEvent(networkState.changeChannelModes(message.prefix(), message.parameters().get(0),
                message.parameters().get(1), message.parameters().subList(2, message.parameters().size())));
    }

    private void handleChannelClearMode(Message message) {
        if (message.parameters().size() >= 2) {
            notifyEvent(networkState.clearChannelModes(
                    message.prefix(), message.parameters().get(0), message.parameters().get(1)));
        }
    }

    private void handleTopic(Message message) {
        List<String> parameters = message.parameters();
        if (parameters.size() < 2) {
            return;
        }
        long channelTimestamp = parameters.size() >= 4 ? parseTimestamp(parameters.get(parameters.size() - 3)) : 0;
        long topicTimestamp = parameters.size() >= 3 ? parseTimestamp(parameters.get(parameters.size() - 2)) : 0;
        notifyEvent(networkState.changeChannelTopic(message.prefix(), parameters.get(0),
                channelTimestamp, topicTimestamp, parameters.get(parameters.size() - 1)));
    }

    private void handleKick(Message message) {
        if (message.parameters().size() < 2) {
            return;
        }
        String channel = message.parameters().get(0);
        String targetNumeric = message.parameters().get(1);
        notifyEvent(networkState.kickUser(message.prefix(), targetNumeric, channel, parameter(message, 2)));
        if (servicesByNumeric.containsKey(targetNumeric)) {
            send("%s L %s", targetNumeric, channel);
        }
    }

    void setEventListener(java.util.function.Consumer<P10Event> listener) {
        this.eventListener = listener;
    }

    private synchronized void notifyEvent(P10Event event) {
        if (event == null) {
            return;
        }
        observeRelayEvent(event);
        java.util.function.Consumer<P10Event> listener = eventListener;
        if (listener != null) {
            try {
                listener.accept(event);
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "Event listener failed", ex);
            }
        }
        for (ServiceBinding service : services) {
            try {
                service.service().onNetworkEvent(context(service), event);
            } catch (RuntimeException ex) {
                LOG.log(Level.SEVERE, "Service " + service.definition().nick()
                        + " failed to handle a P10 network event", ex);
            }
        }
    }

    private void notifyEvents(List<P10Event> events) {
        for (P10Event event : events) {
            notifyEvent(event);
        }
    }

    /** After the uplink burst, set the saved topic on channels that have none. */
    private synchronized void restoreSavedTopics() {
        ServiceBinding chanServ = services.stream()
                .filter(service -> "chanserv".equalsIgnoreCase(service.definition().type()))
                .findFirst().orElse(null);
        if (chanServ == null) {
            return;
        }
        ServiceContext context = context(chanServ);
        for (P10Channel channel : networkState.channels()) {
            if (!channel.topic().isBlank() || channel.timestamp() <= 0
                    || !channel.memberNumerics().contains(chanServ.numeric())) {
                continue;
            }
            String topic = burstTopic(channel.name());
            if (topic.isBlank() || !validTopic(topic)) {
                continue;
            }
            context.setChannelTopic(channel.name(), topic);
        }
    }

    /** Topics may carry IRC formatting codes (bold, color, reset, reverse, italic, underline, strike, monospace). */
    static boolean validTopic(String topic) {
        return topic != null && topic.length() <= 300 && topic.chars().noneMatch(
                character -> Character.isISOControl(character) && "\u0002\u0003\u000F\u0011\u0016\u001D\u001E\u001F"
                        .indexOf(character) < 0);
    }

    private synchronized void trackServiceChannelMembership() {
        if (servicesJoined) {
            return;
        }
        for (BurstChannel burst : burstChannels.values()) {
            long timestamp = networkState.channel(burst.name()).map(P10Channel::timestamp)
                    .filter(value -> value > 0).orElse(burst.timestamp());
            for (BurstMember member : burst.members()) {
                pendingBurstJoins.remove(member.service().numeric() + " " + channelKey(burst.name()));
                notifyEvent(networkState.joinChannel(member.service().numeric(), burst.name(), timestamp,
                        member.mode()));
            }
        }
        servicesJoined = true;
    }

    private void dispatchMessage(Message message, boolean notice) {
        if (message.parameters().size() < 2 || message.prefix().isBlank()) {
            return;
        }
        String targets = message.parameters().get(0);
        String text = String.join(" ", message.parameters().subList(1, message.parameters().size()));
        String sourceNick = networkState.userByNumeric(message.prefix())
                .map(P10User::nick)
                .orElse(message.prefix());
        for (String target : targets.split(",")) {
            ServiceBinding service = notice ? null : serviceForTarget(target);
            if (service != null) {
                if (!target.contains("@") && isCredentialCommand(text)) {
                    try {
                        context(service).reply(message.prefix(), "For your security, send this command to "
                                + service.definition().nick() + "@" + config.serverName() + ".");
                    } catch (RuntimeException ex) {
                        LOG.log(Level.WARNING, "Could not reject a credential command sent by numeric", ex);
                    }
                    continue;
                }
                try {
                    service.service().onMessage(context(service), message.prefix(), sourceNick, text);
                } catch (RuntimeException ex) {
                    LOG.log(Level.SEVERE, "Service " + service.definition().nick()
                            + " failed to handle a message", ex);
                }
            } else if (pendingRelaysByNick.containsKey(target.toLowerCase(Locale.ROOT))) {
                notifyEvent(new P10Event.MessageReceived(message.prefix(), sourceNick, target, text, notice));
            } else if (target.startsWith("#") || target.startsWith("+") || isLocalClient(target)) {
                notifyEvent(new P10Event.MessageReceived(message.prefix(), sourceNick, target, text, notice));
            }
        }
    }

    private static boolean isCredentialCommand(String text) {
        int space = text.indexOf(' ');
        return CREDENTIAL_COMMANDS.contains((space < 0 ? text : text.substring(0, space)).toUpperCase(Locale.ROOT));
    }

    /** Resolves a service by numeric or by the P10 "nick@server" form addressed to this server. */
    private ServiceBinding serviceForTarget(String target) {
        ServiceBinding byNumeric = servicesByNumeric.get(target);
        if (byNumeric != null) {
            return byNumeric;
        }
        int at = target.indexOf('@');
        if (at <= 0 || !target.substring(at + 1).equalsIgnoreCase(config.serverName())) {
            return null;
        }
        String nick = target.substring(0, at);
        return services.stream()
                .filter(binding -> binding.definition().nick().equalsIgnoreCase(nick))
                .findFirst().orElse(null);
    }

    private ServiceContext context(ServiceBinding service) {
        return new ServiceContext() {
            @Override
            public String serviceNick() {
                return service.definition().nick();
            }

            @Override
            public String serviceNumeric() {
                return service.numeric();
            }

            @Override
            public String serverNumeric() {
                return config.numeric();
            }

            @Override
            public OptionalLong serverLatencyMs(String serverNumeric) {
                return P10Link.this.serverLatencyMs(serverNumeric);
            }

            @Override
            public void sendRaw(String line) {
                if (line == null || line.isBlank() || line.chars().anyMatch(
                        character -> character == '\r' || character == '\n' || character == 0)) {
                    throw new IllegalArgumentException("P10 output must be a single non-empty line");
                }
                send("%s", line);
            }

            @Override
            public P10NetworkState networkState() {
                return networkState;
            }

            @Override
            public void reply(String sourceNumeric, String reply) {
                if (!isUserNumeric(sourceNumeric)) {
                    throw new IllegalArgumentException("Invalid P10 source numeric");
                }
                if (reply == null || reply.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Service replies must be a single line");
                }
                send("%s P %s :%s", service.numeric(), sourceNumeric, reply);
            }

            @Override
            public void notice(String sourceNumeric, String notice) {
                if (!isUserNumeric(sourceNumeric)) {
                    throw new IllegalArgumentException("Invalid P10 source numeric");
                }
                if (notice == null || notice.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Service notices must be a single line");
                }
                send("%s O %s :%s", service.numeric(), sourceNumeric, notice);
            }

            @Override
            public void killUser(String targetNumeric, String reason) {
                if (!isUserNumeric(targetNumeric) || reason == null
                        || reason.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Invalid kill request");
                }
                send("%s D %s :%s!%s (%s)", service.numeric(), targetNumeric, config.serverName(),
                        service.definition().nick(), reason);
                notifyEvent(networkState.removeUser(targetNumeric, "Killed (" + reason + ")"));
            }

            @Override
            public void kickUser(String channel, String targetNumeric, String reason) {
                if (!validChannelName(channel) || !isUserNumeric(targetNumeric) || reason == null
                        || reason.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Invalid kick request");
                }
                send("%s K %s %s :%s", service.numeric(), channel, targetNumeric, reason);
                notifyEvent(networkState.kickUser(service.numeric(), targetNumeric, channel, reason));
            }

            @Override
            public String localServiceNick(String type) {
                return services.stream().filter(candidate -> candidate.definition().type().equals(type))
                        .map(candidate -> candidate.definition().nick()).findFirst().orElse("");
            }

            @Override
            public boolean joinLocalService(String serviceNick, String channel, boolean op) {
                if (!validChannelName(channel)) {
                    throw new IllegalArgumentException("Invalid channel name");
                }
                ServiceBinding target = services.stream()
                        .filter(candidate -> candidate.definition().nick().equalsIgnoreCase(serviceNick))
                        .findFirst().orElse(null);
                if (target == null) {
                    return false;
                }
                BurstChannel burst = consumeBurstJoin(target.numeric(), channel);
                long timestamp = burst != null ? burst.timestamp()
                        : networkState.channel(channel).map(P10Channel::timestamp)
                                .filter(value -> value > 0).orElse(System.currentTimeMillis() / 1000);
                if (burst == null) {
                    send("%s J %s %d", target.numeric(), channel, timestamp);
                }
                char memberMode = burst != null ? burst.modeOf(target.numeric()) : '\0';
                if (op) {
                    memberMode = serviceOpMode(target.numeric(), 'o');
                    if (memberMode == 'y') {
                        send("%s OM %s -o+y %s %s", target.numeric(), channel,
                                target.numeric(), target.numeric());
                    } else {
                        send("%s OM %s +o %s", target.numeric(), channel, target.numeric());
                    }
                }
                notifyEvent(networkState.joinChannel(target.numeric(), channel, timestamp, memberMode));
                return true;
            }

            @Override
            public String introduceUser(String nick, String ident, String host, String ipAddress,
                    String realName, String modes) {
                return introduceLocalUser(nick, ident, host, ipAddress, realName, modes);
            }

            @Override
            public void joinChannelAs(String userNumeric, String channel) {
                joinLocalUser(userNumeric, channel);
            }

            @Override
            public void quitUser(String userNumeric, String reason) {
                quitLocalUser(userNumeric, reason);
            }

            @Override
            public void partChannelAs(String userNumeric, String channel, String reason) {
                partLocalUser(userNumeric, channel, reason);
            }

            @Override
            public void noticeAs(String sourceNumeric, String targetNumeric, String message) {
                noticeFromLocalUser(sourceNumeric, targetNumeric, message);
            }

            @Override
            public void joinChannel(String channel) {
                if (!validChannelName(channel)) {
                    throw new IllegalArgumentException("Invalid channel name");
                }
                BurstChannel burst = consumeBurstJoin(service.numeric(), channel);
                if (burst != null) {
                    notifyEvent(networkState.joinChannel(service.numeric(), channel, burst.timestamp(),
                            burst.modeOf(service.numeric())));
                    return;
                }
                long timestamp = networkState.channel(channel).map(P10Channel::timestamp)
                        .filter(value -> value > 0).orElse(System.currentTimeMillis() / 1000);
                send("%s J %s %d", service.numeric(), channel, timestamp);
                notifyEvent(networkState.joinChannel(service.numeric(), channel, timestamp));
            }

            @Override
            public void partChannel(String channel, String reason) {
                if (!validChannelName(channel) || reason == null
                        || reason.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Invalid channel part request");
                }
                send("%s L %s :%s", service.numeric(), channel, reason);
                notifyEvent(networkState.partChannel(service.numeric(), channel, reason));
            }

            @Override
            public void setUserAccount(String targetNumeric, String accountName, long accountTimestamp,
                    long accountId) {
                if (!isUserNumeric(targetNumeric) || accountName == null
                        || accountName.isBlank()
                        || accountName.chars().anyMatch(character -> Character.isWhitespace(character)
                                || Character.isISOControl(character) || character == ':')
                        || accountTimestamp < 0 || accountId < 0) {
                    throw new IllegalArgumentException("Invalid P10 account assignment");
                }
                send("%s AC %s %s %d %d", config.numeric(), targetNumeric, accountName, accountTimestamp, accountId);
                notifyEvent(networkState.changeUserAccount(
                        targetNumeric, accountName, accountTimestamp, accountId, 0));
            }

            @Override
            public void setChannelModes(String channel, String modeChange, List<String> arguments) {
                if (!validChannelName(channel) || modeChange == null
                        || !modeChange.matches("[+-][A-Za-z0-9+-]+")
                        || arguments == null
                        || arguments.stream().anyMatch(argument -> argument == null || argument.isEmpty()
                                || argument.chars().anyMatch(character -> Character.isWhitespace(character)
                                        || Character.isISOControl(character) || character == ':'))) {
                    throw new IllegalArgumentException("Invalid channel mode request");
                }
                String parameters = arguments.isEmpty() ? "" : " " + String.join(" ", arguments);
                send("%s %s %s %s%s", service.numeric(), modeCommand(service.numeric(), channel), channel,
                        modeChange, parameters);
                notifyEvent(networkState.changeChannelModes(service.numeric(), channel, modeChange, arguments));
            }

            @Override
            public void setChannelTopic(String channel, String topic) {
                if (!validChannelName(channel) || !validTopic(topic)) {
                    throw new IllegalArgumentException("Invalid channel topic");
                }
                P10Channel current = networkState.channel(channel)
                        .filter(snapshot -> snapshot.memberNumerics().contains(service.numeric()))
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Service must be on the channel to set its topic"));
                long channelTimestamp = current.timestamp();
                long topicTimestamp = System.currentTimeMillis() / 1000;
                send("%s T %s %d %d :%s", service.numeric(), channel,
                        channelTimestamp, topicTimestamp, topic);
                notifyEvent(networkState.changeChannelTopic(service.numeric(), channel,
                        channelTimestamp, topicTimestamp, topic));
            }

            @Override
            public void sendChannelMessage(String channel, String message) {
                if (!validChannelName(channel) || message == null || message.isBlank()
                        || message.length() > 400 || message.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Invalid channel message");
                }
                if (networkState.channel(channel)
                        .filter(current -> current.memberNumerics().contains(service.numeric()))
                        .isEmpty()) {
                    throw new IllegalArgumentException("Service must be on the channel to send a channel message");
                }
                send("%s P %s :%s", service.numeric(), channel, message);
            }

            @Override
            public void inviteUser(String channel, String targetNumeric) {
                if (!validChannelName(channel) || !isUserNumeric(targetNumeric)) {
                    throw new IllegalArgumentException("Invalid channel invitation");
                }
                P10User target = networkState.userByNumeric(targetNumeric)
                        .orElseThrow(() -> new IllegalArgumentException("Invite target is not online"));
                send("%s I %s :%s", service.numeric(), target.nick(), channel);
            }

            @Override
            public void setChannelMemberMode(String channel, String targetNumeric, char mode, boolean enabled) {
                if (!validChannelName(channel)
                        || !isUserNumeric(targetNumeric) || "ovhaqy".indexOf(mode) < 0) {
                    throw new IllegalArgumentException("Invalid channel member mode request");
                }
                send("%s %s %s %s%c %s", service.numeric(), modeCommand(service.numeric(), channel), channel,
                        enabled ? "+" : "-", serviceOpMode(targetNumeric, mode), targetNumeric);
            }
        };
    }

    private synchronized String introduceLocalUser(String nick, String ident, String host, String ipAddress,
            String realName, String modes) {
        if (!isP10Token(nick) || !isP10Token(ident) || !isP10Token(host) || nick.length() > 30
                || ident.length() > 10 || host.length() > 63 || realName == null || realName.isBlank()
                || realName.length() > 50 || realName.chars().anyMatch(Character::isISOControl)
                || modes == null || !modes.matches("[A-Za-z]*")) {
            throw new IllegalArgumentException("Invalid user description");
        }
        if (!servicesJoined || writer == null) {
            throw new IllegalStateException("The link to the uplink is not synchronized yet");
        }
        if (networkState.userByNick(nick).isPresent()) {
            throw new IllegalArgumentException("Nickname is already in use");
        }
        String numeric = allocateUserNumeric();
        long now = System.currentTimeMillis() / 1000;
        String ip = TrustCidr.encodeP10Ipv4(ipAddress);
        send("%s N %s 2 %d %s %s +%s %s %s :%s", config.numeric(), nick, now, ident, host, modes, ip,
                numeric, realName);
        notifyEvents(networkState.introduceUser(new P10User(numeric, nick, ident, host, config.numeric(), now,
                modes("+" + modes), realName, "", 0, 0, 0, "", "", "", Set.of(),
                ipAddress == null ? "" : ipAddress)));
        return numeric;
    }

    private synchronized void joinLocalUser(String userNumeric, String channel) {
        requireOwnedUser(userNumeric);
        if (!validChannelName(channel)) {
            throw new IllegalArgumentException("Invalid channel name");
        }
        long timestamp = networkState.channel(channel).map(P10Channel::timestamp)
                .filter(value -> value > 0).orElse(System.currentTimeMillis() / 1000);
        send("%s J %s %d", userNumeric, channel, timestamp);
        notifyEvent(networkState.joinChannel(userNumeric, channel, timestamp));
    }

    private synchronized void quitLocalUser(String userNumeric, String reason) {
        requireOwnedUser(userNumeric);
        if (reason == null || reason.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid quit reason");
        }
        send("%s Q :%s", userNumeric, reason);
        notifyEvent(networkState.removeUser(userNumeric, reason));
    }

    /** Only users introduced through the context (never services) may be driven by other services. */
    private synchronized void partLocalUser(String userNumeric, String channel, String reason) {
        requireOwnedUser(userNumeric);
        if (!validChannelName(channel) || reason == null || reason.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid channel part request");
        }
        send("%s L %s :%s", userNumeric, channel, reason);
        notifyEvent(networkState.partChannel(userNumeric, channel, reason));
    }

    private synchronized void noticeFromLocalUser(String sourceNumeric, String targetNumeric, String message) {
        requireOwnedUser(sourceNumeric);
        if (!isUserNumeric(targetNumeric) || message == null
                || message.chars().anyMatch(character -> character == '\r' || character == '\n' || character == 0)) {
            throw new IllegalArgumentException("Invalid notice");
        }
        send("%s O %s :%s", sourceNumeric, targetNumeric, message);
    }

    /** True for a user introduced by a service module (a fake or patrol client), not for a service itself. */
    private boolean isLocalClient(String numeric) {
        return !servicesByNumeric.containsKey(numeric) && networkState.userByNumeric(numeric)
                .filter(user -> user.serverNumeric().equals(config.numeric())).isPresent();
    }

    private void requireOwnedUser(String userNumeric) {
        P10User user = networkState.userByNumeric(userNumeric).orElse(null);
        if (user == null || !user.serverNumeric().equals(config.numeric())
                || servicesByNumeric.containsKey(userNumeric)) {
            throw new IllegalArgumentException("Not a local non-service user");
        }
    }

    private String allocateUserNumeric() {
        for (int attempt = 0; attempt < MAX_SERVICES; attempt++) {
            int index = nextRelayNumeric++;
            if (nextRelayNumeric >= MAX_SERVICES) {
                nextRelayNumeric = services.size();
            }
            String numeric = serviceNumeric(config.numeric(), index);
            if (networkState.userByNumeric(numeric).isEmpty()) {
                return numeric;
            }
        }
        throw new IllegalStateException("No P10 user numeric is available");
    }

    private static boolean isP10Token(String value) {
        return value != null && !value.isEmpty() && value.chars().noneMatch(
                character -> Character.isWhitespace(character) || Character.isISOControl(character)
                        || character == ':');
    }

    /** With extendedModes, local services carry +y instead of +o. */
    private char serviceOpMode(String numeric, char mode) {
        boolean extended = services.stream()
                .filter(service -> "chanserv".equalsIgnoreCase(service.definition().type()))
                .anyMatch(service -> Boolean.parseBoolean(
                        service.definition().options().getOrDefault("extendedModes", "false")));
        return mode == 'o' && extended && servicesByNumeric.containsKey(numeric) ? 'y' : mode;
    }

    private static String serviceUserModes(ServiceDefinition definition) {
        return "a4stats".equalsIgnoreCase(definition.type())
                || "helpserv".equalsIgnoreCase(definition.type())
                || "spamscan".equalsIgnoreCase(definition.type())
                ? "oikr" : "oikrd";
    }

    /** The topic saved by a service (ChanServ SETTOPIC); blank when none is stored. */
    private String burstTopic(String channel) {
        for (ServiceBinding service : services) {
            String topic = service.service().savedChannelTopic(channel);
            if (!topic.isBlank()) {
                return topic;
            }
        }
        return "";
    }

    /** Use OPMODE until this service has joined the channel. */
    private String modeCommand(String numeric, String channel) {
        boolean joined = networkState.channel(channel)
                .map(current -> current.memberNumerics().contains(numeric))
                .orElse(false);
        return joined ? "M" : "OM";
    }

    private static boolean validChannelName(String channel) {
        return channel != null && (channel.startsWith("#") || channel.startsWith("+"))
                && channel.length() >= 2
                && channel.chars().noneMatch(character -> Character.isWhitespace(character)
                        || Character.isISOControl(character) || character == ',' || character == ':');
    }

    private static Set<Character> modes(String modeString) {
        Set<Character> modes = new HashSet<>();
        boolean adding = true;
        for (char mode : modeString.toCharArray()) {
            if (mode == '+') {
                adding = true;
            } else if (mode == '-') {
                adding = false;
            } else if (adding) {
                modes.add(mode);
            } else {
                modes.remove(mode);
            }
        }
        return Set.copyOf(modes);
    }

    private static long parseTimestamp(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String parameter(Message message, int index) {
        return message.parameters().size() > index ? message.parameters().get(index) : "";
    }

    private Message parse(String line) {
        String value = line.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.startsWith("@")) {
            int tagsEnd = value.indexOf(' ');
            if (tagsEnd < 0) {
                return null;
            }
            value = value.substring(tagsEnd + 1).trim();
            if (value.isEmpty()) {
                return null;
            }
        }
        int trailingStart = value.indexOf(" :");
        String trailing = null;
        if (trailingStart >= 0) {
            trailing = value.substring(trailingStart + 2);
            value = value.substring(0, trailingStart);
        }
        String[] tokens = value.split("\\s+");
        if (tokens.length == 0) {
            return null;
        }
        int commandIndex;
        String prefix;
        if (tokens[0].startsWith(":")) {
            prefix = tokens[0].substring(1);
            commandIndex = 1;
        } else if ("G".equalsIgnoreCase(tokens[0]) || "PING".equalsIgnoreCase(tokens[0])
                || "EB".equalsIgnoreCase(tokens[0]) || "SERVER".equalsIgnoreCase(tokens[0])) {
            prefix = "";
            commandIndex = 0;
        } else {
            prefix = tokens[0];
            commandIndex = 1;
        }
        if (commandIndex >= tokens.length) {
            return null;
        }
        List<String> parameters = new ArrayList<>();
        for (int index = commandIndex + 1; index < tokens.length; index++) {
            parameters.add(tokens[index]);
        }
        if (trailing != null) {
            parameters.add(trailing);
        }
        return new Message(prefix, tokens[commandIndex].toUpperCase(Locale.ROOT), List.copyOf(parameters));
    }

    private synchronized void send(String format, Object... args) {
        PrintWriter output = writer;
        if (output == null) {
            throw new IllegalStateException("P10 connection is not active");
        }
        String line = format.formatted(args);
        if (line.indexOf('\r') >= 0 || line.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("P10 output must be a single line");
        }
        debugLine(">>", line);
        output.println(line);
        checkWriter();
    }

    private void checkWriter() {
        PrintWriter output = writer;
        if (output != null && output.checkError()) {
            throw new IllegalStateException("Could not write to P10 connection");
        }
    }

    private void debugLine(String direction, String line) {
        if (!debug) {
            return;
        }
        String logged = redact(line);
        System.out.println(direction + " " + logged);
    }

    static String redact(String line) {
        if (line.regionMatches(true, 0, "PASS ", 0, 5)) {
            return "PASS <redacted>";
        }
        String[] tokens = line.split(" ", 6);
        for (int index = 0; index < tokens.length && index < 2; index++) {
            if ("AUTHENTICATE".equalsIgnoreCase(tokens[index])) {
                return String.join(" ", java.util.Arrays.copyOfRange(tokens, 0, index + 1)) + " <redacted>";
            }
        }
        return redactMessage(line, tokens);
    }

    /** Hides the arguments of password-bearing commands in messages such as "ABAAA P chanserv@host :AUTH user pw". */
    private static String redactMessage(String line, String[] tokens) {
        boolean isMessage = false;
        for (int index = 0; index < tokens.length && index < 2; index++) {
            isMessage |= MESSAGE_COMMANDS.contains(tokens[index].toUpperCase(Locale.ROOT));
        }
        if (!isMessage || tokens.length < 3) {
            return line;
        }
        int trailingStart = line.indexOf(" :");
        if (trailingStart < 0) {
            return line;
        }
        String text = line.substring(trailingStart + 2);
        int space = text.indexOf(' ');
        String word = space < 0 ? text : text.substring(0, space);
        if (space < 0 || !SENSITIVE_COMMANDS.contains(word.toUpperCase(Locale.ROOT))) {
            return line;
        }
        return line.substring(0, trailingStart + 2) + word + " <redacted>";
    }
}
