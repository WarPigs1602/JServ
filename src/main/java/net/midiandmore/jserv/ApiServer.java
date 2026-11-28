package net.midiandmore.jserv;

import com.google.re2j.Pattern;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import java.io.InputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * HTTPS management API. Every request needs a bearer token and the additional password; see the
 * Management API section of the README for the endpoints.
 */
final class ApiServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ApiServer.class.getName());
    private static final int MAX_ARGUMENTS = 100;
    private static final int MAX_ARGUMENT_LENGTH = 255;
    private static final int MAX_PARAMETER_LENGTH = 400;
    private static final int MAX_LIST_PARAMETERS = 20;
    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("\\{([a-z][a-z0-9_]*)\\}");

    /** Connection to the P10 link; implemented by Main, faked in tests. */
    interface Backend {
        String serverNumeric();

        Optional<String> serviceNumeric(String serviceNick);

        void sendLine(String line);

        List<ApiFunction> functions(String serviceNick);

        JsonObject call(String serviceNick, String function, Map<String, List<String>> arguments);
    }

    private static final class RequestException extends Exception {
        private final int status;
        private final String code;
        private final String detail;

        private RequestException(int status, String code) {
            this(status, code, null);
        }

        private RequestException(int status, String code, String detail) {
            this.status = status;
            this.code = code;
            this.detail = detail;
        }
    }

    private final P10NetworkState networkState;
    private final List<ServiceDefinition> services;
    private final ApiConfig config;
    private final Backend backend;
    private final byte[] tokenHash;
    private final byte[] passwordHash;
    private final ArrayDeque<Long> mutatingRequests = new ArrayDeque<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            2, 8, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "jserv-api-client");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    private final ApiWebSocket webSocket;

    ApiServer(ApiConfig config, P10NetworkState networkState, List<ServiceDefinition> services,
            Backend backend) {
        this(new InetSocketAddress("127.0.0.1", config.port()), config, loadSslContext(config.tls()),
                networkState, services, backend);
    }

    /** A null SSL context serves plain ws:// and is meant for tests only. */
    ApiServer(InetSocketAddress address, ApiConfig config, SSLContext sslContext,
            P10NetworkState networkState, List<ServiceDefinition> services, Backend backend) {
        if (!config.enabled()) {
            throw new IllegalArgumentException("Cannot start the API server when it is disabled");
        }
        if (address.getAddress() == null || !address.getAddress().isLoopbackAddress()) {
            workers.shutdownNow();
            throw new IllegalArgumentException("The API listener must bind to a loopback address");
        }
        this.config = config;
        this.networkState = networkState;
        this.services = List.copyOf(services);
        this.backend = backend;
        this.tokenHash = sha256(config.token().getBytes(StandardCharsets.UTF_8));
        this.passwordHash = sha256(config.password().getBytes(StandardCharsets.UTF_8));
        webSocket = new ApiWebSocket(address, sslContext,
                handshake -> authorized(handshake.getFieldValue("Authorization"),
                        handshake.getFieldValue("X-API-Password")),
                request -> runInstruction(request), workers);
        try {
            webSocket.startAndAwait();
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
    }

    int webSocketPort() {
        return webSocket.getPort();
    }

    private boolean authorized(String authorization, String password) {
        boolean tokenOk = authorization != null && authorization.startsWith("Bearer ")
                && MessageDigest.isEqual(tokenHash,
                        sha256(authorization.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8)));
        boolean passwordOk = password != null
                && MessageDigest.isEqual(passwordHash, sha256(password.getBytes(StandardCharsets.UTF_8)));
        return tokenOk & passwordOk;
    }

    static SSLContext loadSslContext(ApiConfig.TlsConfig tls) {
        if (tls == null) {
            return null;
        }
        char[] password = tls.keystorePassword().toCharArray();
        try (InputStream input = Files.newInputStream(Path.of(tls.keystore()))) {
            KeyStore keyStore = KeyStore.getInstance(tls.keystoreType());
            keyStore.load(input, password);
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return context;
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to load the API TLS keystore", ex);
        }
    }

    record Outcome(int status, JsonObject envelope) {
    }

    static JsonObject parseObject(String text) {
        try (JsonReader reader = Json.createReader(new StringReader(text))) {
            return reader.readObject();
        } catch (JsonException | IllegalStateException ex) {
            return null;
        }
    }

    /** Runs one stream or WebSocket instruction; the envelope carries the optional client-chosen id. */
    Outcome runInstruction(JsonObject request) {
        String id = request != null && request.get("id") instanceof JsonString text
                && text.getString().length() <= 64 ? text.getString() : null;
        int status;
        JsonObject envelope;
        try {
            if (request == null || !(request.get("type") instanceof JsonString type)) {
                throw new RequestException(400, "invalid_request", "type");
            }
            JsonValue result;
            switch (type.getString()) {
                case "query" -> result = execute(Json.createObjectBuilder()
                        .add("command", request.getOrDefault("command", JsonValue.NULL))
                        .add("arguments", request.getOrDefault("arguments", JsonValue.NULL)).build());
                case "capabilities" -> result = capabilities();
                case "command" -> result = executeCommand(streamString(request, "name"), streamParams(request));
                case "function" -> result = executeFunction(streamString(request, "service"),
                        streamString(request, "function"), streamParams(request));
                default -> throw new RequestException(400, "invalid_request", "type");
            }
            status = 200;
            envelope = ok(result);
        } catch (RequestException ex) {
            status = ex.status;
            envelope = error(ex.code, ex.detail);
        } catch (RuntimeException ex) {
            LOG.log(Level.SEVERE, "API stream instruction failed unexpectedly", ex);
            status = 500;
            envelope = error("internal_error", null);
        }
        JsonObjectBuilder pushed = Json.createObjectBuilder();
        if (id != null) {
            pushed.add("id", id);
        }
        envelope.forEach(pushed::add);
        return new Outcome(status, pushed.build());
    }

    private static String streamString(JsonObject request, String key) throws RequestException {
        if (!(request.get(key) instanceof JsonString text)) {
            throw new RequestException(400, "invalid_request", key);
        }
        return text.getString();
    }

    private static JsonObject streamParams(JsonObject request) {
        JsonValue params = request.get("params");
        return Json.createObjectBuilder().add("params", params == null ? JsonValue.EMPTY_JSON_OBJECT : params)
                .build();
    }

    /** Forwards a network event to all connected WebSocket clients. */
    void publish(P10Event event) {
        JsonObject json = ApiEvents.toJson(event);
        if (json != null) {
            webSocket.publish(json);
        }
    }

    @Override
    public void close() {
        if (webSocket != null) {
            webSocket.shutdown();
        }
        workers.shutdownNow();
        try {
            if (!workers.awaitTermination(2, TimeUnit.SECONDS)) {
                LOG.warning("API workers did not stop within two seconds");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }


    private JsonValue capabilities() {
        JsonArrayBuilder queries = Json.createArrayBuilder();
        List.of("ISON", "ISACCOUNTON", "WHOIS", "ONCHAN", "STATUS", "SERVICESONCHAN", "COUNTHOST")
                .forEach(queries::add);
        JsonObjectBuilder commands = Json.createObjectBuilder();
        config.commands().values().stream()
                .sorted(java.util.Comparator.comparing(ApiConfig.CommandConfig::name))
                .forEach(command -> {
                    JsonObjectBuilder params = Json.createObjectBuilder();
                    command.params().values().forEach(param -> params.add(param.name(),
                            Json.createObjectBuilder().add("description", param.description())
                                    .add("multiword", param.multiword())));
                    commands.add(command.name(), Json.createObjectBuilder()
                            .add("description", command.description())
                            .add("source", command.source())
                            .add("params", params));
                });
        JsonObjectBuilder serviceFunctions = Json.createObjectBuilder();
        for (ServiceDefinition service : services) {
            if (!config.serviceFunctions().containsKey(service.nick().toLowerCase(Locale.ROOT))) {
                continue;
            }
            JsonArrayBuilder functions = Json.createArrayBuilder();
            for (ApiFunction function : backend.functions(service.nick())) {
                if (!config.allows(service.nick(), function.name())) {
                    continue;
                }
                JsonObjectBuilder params = Json.createObjectBuilder();
                function.params().forEach(param -> params.add(param.name(), Json.createObjectBuilder()
                        .add("description", param.description())
                        .add("required", param.required())
                        .add("list", param.list())));
                functions.add(Json.createObjectBuilder().add("name", function.name())
                        .add("description", function.description()).add("params", params));
            }
            serviceFunctions.add(service.nick(), functions);
        }
        return Json.createObjectBuilder().add("queries", queries).add("commands", commands)
                .add("services", serviceFunctions).build();
    }

    private JsonObject paramsObject(JsonObject request) throws RequestException {
        if (request.size() > 1 || (request.size() == 1 && !request.containsKey("params"))) {
            throw new RequestException(400, "invalid_request");
        }
        JsonValue params = request.get("params");
        if (params == null) {
            return Json.createObjectBuilder().build();
        }
        if (!(params instanceof JsonObject object)) {
            throw new RequestException(400, "invalid_request");
        }
        return object;
    }

    private JsonValue executeCommand(String name, JsonObject request) throws RequestException {
        ApiConfig.CommandConfig command = config.commands().get(name);
        if (command == null) {
            throw new RequestException(404, "unknown_command");
        }
        JsonObject provided = paramsObject(request);
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : provided.keySet()) {
            if (!command.params().containsKey(key)) {
                throw new RequestException(400, "unknown_parameter", key);
            }
        }
        for (ApiConfig.ParamConfig param : command.params().values()) {
            values.put(param.name(), commandValue(param, provided.get(param.name())));
        }
        String sourceNumeric = command.serverSource()
                ? backend.serverNumeric()
                : backend.serviceNumeric(command.source())
                        .orElseThrow(() -> new RequestException(503, "unavailable", "source service"));
        var matcher = PLACEHOLDER.matcher(command.template());
        StringBuilder line = new StringBuilder(sourceNumeric).append(' ');
        while (matcher.find()) {
            String placeholder = matcher.group(1);
            String replacement = switch (placeholder) {
                case "server" -> backend.serverNumeric();
                case "source" -> sourceNumeric;
                case "now" -> Long.toString(System.currentTimeMillis() / 1000);
                default -> values.get(placeholder);
            };
            matcher.appendReplacement(line, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(line);
        reserveRequest();
        try {
            backend.sendLine(line.toString());
        } catch (IllegalStateException ex) {
            throw new RequestException(503, "unavailable", "P10 link is not connected");
        } catch (IllegalArgumentException ex) {
            throw new RequestException(400, "rejected", "Generated P10 line is invalid");
        }
        LOG.log(Level.INFO, "API command {0} executed", name);
        return Json.createObjectBuilder().add("command", name).add("sent", true).build();
    }

    private String commandValue(ApiConfig.ParamConfig param, JsonValue value) throws RequestException {
        String text;
        if (value instanceof JsonString string) {
            text = string.getString();
        } else if (value != null && value.getValueType() == JsonValue.ValueType.NUMBER) {
            text = value.toString();
        } else {
            throw new RequestException(400, "missing_parameter", param.name());
        }
        int maximum = param.multiword() ? MAX_PARAMETER_LENGTH : MAX_ARGUMENT_LENGTH;
        if (text.isEmpty() || text.length() > maximum || text.chars().anyMatch(Character::isISOControl)
                || (!param.multiword() && (text.startsWith(":")
                        || text.chars().anyMatch(Character::isWhitespace)))
                || !param.pattern().matcher(text).matches()) {
            throw new RequestException(400, "invalid_parameter", param.name());
        }
        return text;
    }

    private JsonValue executeFunction(String serviceNick, String functionName, JsonObject request)
            throws RequestException {
        String name = functionName.toLowerCase(Locale.ROOT);
        if (services.stream().noneMatch(service -> service.nick().equalsIgnoreCase(serviceNick))) {
            throw new RequestException(404, "unknown_service");
        }
        if (!config.allows(serviceNick, name)) {
            throw new RequestException(403, "function_not_allowed");
        }
        ApiFunction function = backend.functions(serviceNick).stream()
                .filter(candidate -> candidate.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new RequestException(404, "unknown_function"));
        JsonObject provided = paramsObject(request);
        Map<String, ApiFunction.Param> declared = function.params().stream()
                .collect(Collectors.toMap(ApiFunction.Param::name, param -> param));
        Map<String, List<String>> arguments = new LinkedHashMap<>();
        for (String key : provided.keySet()) {
            ApiFunction.Param param = declared.get(key);
            if (param == null) {
                throw new RequestException(400, "unknown_parameter", key);
            }
            arguments.put(key, functionValues(param, provided.get(key)));
        }
        for (ApiFunction.Param param : function.params()) {
            if (param.required() && !arguments.containsKey(param.name())) {
                throw new RequestException(400, "missing_parameter", param.name());
            }
        }
        reserveRequest();
        try {
            JsonObject result = backend.call(serviceNick, name, Map.copyOf(arguments));
            LOG.log(Level.INFO, "API function {0}.{1} executed", new Object[] {serviceNick, name});
            return result;
        } catch (IllegalArgumentException ex) {
            throw new RequestException(400, "rejected", ex.getMessage());
        } catch (UnsupportedOperationException ex) {
            throw new RequestException(501, "not_supported");
        } catch (IllegalStateException ex) {
            throw new RequestException(503, "unavailable");
        }
    }

    private List<String> functionValues(ApiFunction.Param param, JsonValue value) throws RequestException {
        if (param.list()) {
            if (!(value instanceof JsonArray array) || array.isEmpty() || array.size() > MAX_LIST_PARAMETERS) {
                throw new RequestException(400, "invalid_parameter", param.name());
            }
            List<String> values = new ArrayList<>(array.size());
            for (JsonValue item : array) {
                values.add(scalar(param, item));
            }
            return List.copyOf(values);
        }
        return List.of(scalar(param, value));
    }

    private String scalar(ApiFunction.Param param, JsonValue value) throws RequestException {
        String text;
        if (value instanceof JsonString string) {
            text = string.getString();
        } else if (value != null && value.getValueType() == JsonValue.ValueType.NUMBER) {
            text = value.toString();
        } else {
            throw new RequestException(400, "invalid_parameter", param.name());
        }
        if (text.length() > MAX_PARAMETER_LENGTH) {
            throw new RequestException(400, "invalid_parameter", param.name());
        }
        return text;
    }

    private synchronized void reserveRequest() throws RequestException {
        long now = System.nanoTime();
        long window = TimeUnit.MINUTES.toNanos(1);
        while (!mutatingRequests.isEmpty() && now - mutatingRequests.peekFirst() >= window) {
            mutatingRequests.removeFirst();
        }
        if (mutatingRequests.size() >= config.rateLimitPerMinute()) {
            throw new RequestException(429, "rate_limited");
        }
        mutatingRequests.addLast(now);
    }

    private JsonValue execute(JsonObject request) throws RequestException {
        if (request.size() != 2 || !request.containsKey("command") || !request.containsKey("arguments")
                || request.get("command").getValueType() != JsonValue.ValueType.STRING
                || request.get("arguments").getValueType() != JsonValue.ValueType.ARRAY) {
            throw new RequestException(400, "invalid_request");
        }
        String command = request.getString("command").toUpperCase(Locale.ROOT);
        List<String> arguments = arguments(request.getJsonArray("arguments"));
        JsonValue result = switch (command) {
            case "ISON" -> ison(arguments);
            case "ISACCOUNTON" -> isAccountOn(arguments);
            case "WHOIS" -> whois(arguments);
            case "ONCHAN" -> onChannel(arguments);
            case "STATUS" -> status(arguments);
            case "SERVICESONCHAN" -> servicesOnChannel(arguments);
            case "COUNTHOST" -> countHost(arguments);
            default -> throw new RequestException(400, "unsupported_command");
        };
        return result;
    }

    private List<String> arguments(JsonArray values) throws RequestException {
        if (values.size() > MAX_ARGUMENTS) {
            throw new RequestException(400, "too_many_arguments");
        }
        List<String> arguments = new ArrayList<>(values.size());
        for (JsonValue value : values) {
            if (!(value instanceof jakarta.json.JsonString string)) {
                throw new RequestException(400, "invalid_arguments");
            }
            String argument = string.getString();
            if (argument.isBlank() || argument.length() > MAX_ARGUMENT_LENGTH
                    || argument.chars().anyMatch(Character::isISOControl)) {
                throw new RequestException(400, "invalid_arguments");
            }
            arguments.add(argument);
        }
        return List.copyOf(arguments);
    }

    private JsonValue ison(List<String> arguments) throws RequestException {
        requireCount(arguments, 1, MAX_ARGUMENTS);
        JsonArrayBuilder result = Json.createArrayBuilder();
        arguments.forEach(nick -> result.add(networkState.userByNick(nick).isPresent()));
        return result.build();
    }

    private JsonValue isAccountOn(List<String> arguments) throws RequestException {
        requireCount(arguments, 1, MAX_ARGUMENTS);
        Set<String> onlineAccounts = networkState.users().stream()
                .map(P10User::accountName)
                .filter(account -> account != null && !account.isBlank())
                .map(account -> account.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        JsonArrayBuilder result = Json.createArrayBuilder();
        arguments.forEach(account -> result.add(onlineAccounts.contains(account.toLowerCase(Locale.ROOT))));
        return result.build();
    }

    private JsonValue whois(List<String> arguments) throws RequestException {
        requireCount(arguments, 1, 1);
        P10User user = networkState.userByNick(arguments.get(0))
                .orElseThrow(() -> new RequestException(404, "user_not_found"));
        JsonArrayBuilder channels = Json.createArrayBuilder();
        networkState.channels().stream()
                .filter(channel -> channel.memberNumerics().contains(user.numeric()))
                .map(P10Channel::name)
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .forEach(channels::add);
        JsonObjectBuilder result = Json.createObjectBuilder()
                .add("nick", user.nick())
                .add("ident", user.ident())
                .add("realName", user.realName())
                .add("userModes", user.modes().stream().sorted().map(String::valueOf).collect(Collectors.joining()))
                .add("channels", channels);
        if (user.accountName() == null || user.accountName().isBlank()) {
            result.addNull("accountName");
        } else {
            result.add("accountName", user.accountName());
        }
        return result.build();
    }

    private JsonValue onChannel(List<String> arguments) throws RequestException {
        requireCount(arguments, 2, 2);
        P10User user = networkState.userByNick(arguments.get(0))
                .orElseThrow(() -> new RequestException(404, "user_not_found"));
        P10Channel channel = networkState.channel(arguments.get(1))
                .orElseThrow(() -> new RequestException(404, "channel_not_found"));
        return channel.memberNumerics().contains(user.numeric()) ? JsonValue.TRUE : JsonValue.FALSE;
    }

    private JsonValue status(List<String> arguments) throws RequestException {
        requireCount(arguments, 0, 0);
        return Json.createObjectBuilder()
                .add("users", networkState.users().size())
                .add("channels", networkState.channels().size())
                .add("servers", networkState.servers().size())
                .build();
    }

    private JsonValue servicesOnChannel(List<String> arguments) throws RequestException {
        requireCount(arguments, 1, 1);
        P10Channel channel = networkState.channel(arguments.get(0))
                .orElseThrow(() -> new RequestException(404, "channel_not_found"));
        JsonArrayBuilder result = Json.createArrayBuilder();
        services.stream()
                .map(ServiceDefinition::nick)
                .map(networkState::userByNick)
                .flatMap(java.util.Optional::stream)
                .filter(user -> channel.memberNumerics().contains(user.numeric()))
                .map(P10User::nick)
                .forEach(result::add);
        return result.build();
    }

    private JsonValue countHost(List<String> arguments) throws RequestException {
        requireCount(arguments, 1, MAX_ARGUMENTS);
        List<P10User> users = networkState.users();
        JsonArrayBuilder result = Json.createArrayBuilder();
        for (String pattern : arguments) {
            long count = users.stream()
                    .filter(user -> user.host() != null && globMatches(pattern, user.host()))
                    .count();
            result.add(count);
        }
        return result.build();
    }

    private static void requireCount(List<String> arguments, int minimum, int maximum)
            throws RequestException {
        if (arguments.size() < minimum || arguments.size() > maximum) {
            throw new RequestException(400, "invalid_argument_count");
        }
    }

    private static boolean globMatches(String pattern, String value) {
        int patternIndex = 0;
        int valueIndex = 0;
        int starIndex = -1;
        int retryValueIndex = -1;
        while (valueIndex < value.length()) {
            if (patternIndex < pattern.length()
                    && (pattern.charAt(patternIndex) == '?'
                            || equalIgnoreCase(pattern.charAt(patternIndex), value.charAt(valueIndex)))) {
                patternIndex++;
                valueIndex++;
            } else if (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
                starIndex = patternIndex++;
                retryValueIndex = valueIndex;
            } else if (starIndex >= 0) {
                patternIndex = starIndex + 1;
                valueIndex = ++retryValueIndex;
            } else {
                return false;
            }
        }
        while (patternIndex < pattern.length() && pattern.charAt(patternIndex) == '*') {
            patternIndex++;
        }
        return patternIndex == pattern.length();
    }

    private static boolean equalIgnoreCase(char left, char right) {
        return Character.toLowerCase(left) == Character.toLowerCase(right);
    }

    private static JsonObject ok(JsonValue result) {
        return Json.createObjectBuilder().add("ok", true).add("result", result).build();
    }

    private static JsonObject error(String code, String detail) {
        JsonObjectBuilder builder = Json.createObjectBuilder().add("ok", false).add("error", code);
        if (detail != null) {
            builder.add("detail", detail);
        }
        return builder.build();
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}

