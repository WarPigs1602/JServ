package net.midiandmore.jserv;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

record AppConfig(
        String host,
        int port,
        String password,
        String serverName,
        String description,
        String numeric,
        String ident,
        String account,
        String serviceChannel,
        List<ServiceDefinition> services,
        Map<String, String> database,
        ApiConfig api) {
    AppConfig(
            String host,
            int port,
            String password,
            String serverName,
            String description,
            String numeric,
            String ident,
            String account,
            String serviceChannel,
            List<ServiceDefinition> services,
            Map<String, String> database) {
        this(host, port, password, serverName, description, numeric, ident, account, serviceChannel, services,
                database, ApiConfig.disabled());
    }

    AppConfig(
            String host,
            int port,
            String password,
            String serverName,
            String description,
            String numeric,
            String ident,
            String account,
            String serviceChannel,
            List<ServiceDefinition> services) {
        this(host, port, password, serverName, description, numeric, ident, account, serviceChannel, services,
                    Map.of(), ApiConfig.disabled());
    }

    AppConfig(
            String host,
            int port,
            String password,
            String serverName,
            String description,
            String numeric,
            String ident,
            String account,
            List<ServiceDefinition> services) {
        this(host, port, password, serverName, description, numeric, ident, account, "", services,
                    Map.of(), ApiConfig.disabled());
    }

    AppConfig {
        if (serviceChannel != null && serviceChannel.isEmpty()) {
            serviceChannel = "#twilightzone";
        }
        database = Map.copyOf(database);
        if (api == null) {
            throw new IllegalArgumentException("api configuration must not be null");
        }
        validateServiceChannel(serviceChannel);
    }

    static AppConfig load(Path path) throws IOException {
        try (Reader reader = Files.newBufferedReader(path);
             JsonReader jsonReader = Json.createReader(reader)) {
            JsonObject root = jsonReader.readObject();
            JsonObject connection = requiredObject(root, "connection");
            String host = requiredString(connection, "host");
            int port = requiredPort(connection);
            String password = requiredString(connection, "password");
            String serverName = requiredString(connection, "serverName");
            String description = requiredString(connection, "description");
            String numeric = requiredString(connection, "numeric").toUpperCase(Locale.ROOT);
            String ident = requiredString(connection, "ident");
            String account = requiredString(connection, "account");
            String serviceChannel = optionalString(root, "serviceChannel", "#twilightzone");

            requireToken(host, "connection.host");
            requireToken(serverName, "connection.serverName");
            requireToken(ident, "connection.ident");
            requireToken(account, "connection.account");
            if (!numeric.matches("[A-Z0-9]{2}")) {
                throw new IllegalArgumentException("connection.numeric must contain exactly two P10 characters");
            }

            JsonArray configuredServices = root.getJsonArray("services");
            if (configuredServices == null) {
                throw new IllegalArgumentException("services must be a JSON array");
            }
            List<ServiceDefinition> services = new ArrayList<>();
            Set<String> nicks = new HashSet<>();
            for (JsonValue value : configuredServices) {
                if (!(value instanceof JsonObject service)) {
                    throw new IllegalArgumentException("Every services entry must be a JSON object");
                }
                boolean enabled = service.containsKey("enabled")
                        ? service.getBoolean("enabled")
                        : true;
                if (!enabled) {
                    continue;
                }
                String type = requiredString(service, "type");
                boolean backend = Main.isInternalCommandBackend(type);
                String nick = backend && !service.containsKey("nick")
                        ? type : requiredString(service, "nick");
                ServiceDefinition definition = new ServiceDefinition(
                        type,
                        nick,
                        backend && !service.containsKey("ident") ? type : requiredString(service, "ident"),
                        backend && !service.containsKey("account") ? type : requiredString(service, "account"),
                        requiredString(service, "description"),
                        serviceOptions(service));
                if (!Main.isInternalCommandBackend(type)
                        && !nicks.add(definition.nick().toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Duplicate service nick: " + definition.nick());
                }
                services.add(definition);
            }
            if (services.isEmpty()) {
                throw new IllegalArgumentException("At least one service must be enabled");
            }
            long registeredServiceCount = services.stream()
                    .filter(service -> !Main.isInternalCommandBackend(service.type()))
                    .count();
            if (registeredServiceCount > P10Link.MAX_SERVICES) {
                throw new IllegalArgumentException("Too many enabled services for P10 user numerics");
            }
            List<ServiceDefinition> immutableServices = List.copyOf(services);
            return new AppConfig(host, port, password, serverName, description, numeric, ident, account,
                    serviceChannel, immutableServices, databaseOptions(root), apiOptions(root, immutableServices));
        }
    }

    private static ApiConfig apiOptions(JsonObject root, List<ServiceDefinition> services) {
        if (!root.containsKey("api")) {
            return ApiConfig.disabled();
        }
        JsonObject api = requiredObject(root, "api");
        boolean enabled = optionalBoolean(api, "enabled", false);
        int port = optionalPort(api, "port", ApiConfig.DEFAULT_PORT);
        String token = api.containsKey("token") ? requiredString(api, "token") : "";
        String password = api.containsKey("password") ? requiredString(api, "password") : "";
        ApiConfig.TlsConfig tls = null;
        if (api.containsKey("tls")) {
            JsonObject tlsObject = requiredObject(api, "tls");
            tls = new ApiConfig.TlsConfig(requiredString(tlsObject, "keystore"),
                    requiredString(tlsObject, "keystorePassword"),
                    tlsObject.containsKey("keystoreType") ? requiredString(tlsObject, "keystoreType") : "PKCS12");
        }
        int rateLimit = ApiConfig.DEFAULT_RATE_LIMIT;
        if (api.containsKey("rateLimitPerMinute")) {
            if (api.get("rateLimitPerMinute").getValueType() != JsonValue.ValueType.NUMBER) {
                throw new IllegalArgumentException("api.rateLimitPerMinute must be a number");
            }
            rateLimit = api.getInt("rateLimitPerMinute");
        }
        Set<String> serviceNicks = new HashSet<>();
        services.stream()
                .filter(service -> !Main.isInternalCommandBackend(service.type()))
                .forEach(service -> serviceNicks.add(service.nick().toLowerCase(Locale.ROOT)));
        Map<String, String> serviceAliases = apiServiceAliases(services, serviceNicks);
        Map<String, ApiConfig.CommandConfig> commands = apiCommands(api, serviceNicks, serviceAliases);
        Map<String, Set<String>> serviceFunctions = apiServiceFunctions(api, serviceNicks, serviceAliases);
        return new ApiConfig(enabled, port, token, password, tls, rateLimit, commands, serviceFunctions);
    }

    private static Map<String, String> apiServiceAliases(
            List<ServiceDefinition> services, Set<String> serviceNicks) {
        String operServNick = services.stream()
                .filter(service -> "operserv".equalsIgnoreCase(service.type()))
                .map(ServiceDefinition::nick)
                .findFirst()
                .orElse(null);
        if (operServNick == null) {
            return Map.of();
        }
        Map<String, String> aliases = new java.util.HashMap<>();
        services.stream()
                .filter(service -> Main.isInternalCommandBackend(service.type()))
                .map(ServiceDefinition::nick)
                .filter(nick -> !serviceNicks.contains(nick.toLowerCase(Locale.ROOT)))
                .forEach(nick -> aliases.putIfAbsent(nick.toLowerCase(Locale.ROOT), operServNick));
        return Map.copyOf(aliases);
    }

    private static Map<String, ApiConfig.CommandConfig> apiCommands(
            JsonObject api, Set<String> serviceNicks, Map<String, String> serviceAliases) {
        Map<String, ApiConfig.CommandConfig> commands = new java.util.LinkedHashMap<>();
        if (!api.containsKey("commands")) {
            return commands;
        }
        JsonObject configured = requiredObject(api, "commands");
        for (String name : configured.keySet()) {
            JsonObject command = requiredObject(configured, name);
            String source = command.containsKey("source")
                    ? requiredString(command, "source") : ApiConfig.CommandConfig.SERVER_SOURCE;
            if (!ApiConfig.CommandConfig.SERVER_SOURCE.equalsIgnoreCase(source)) {
                String sourceKey = source.toLowerCase(Locale.ROOT);
                source = serviceNicks.contains(sourceKey) ? source : serviceAliases.get(sourceKey);
            }
            if (!ApiConfig.CommandConfig.SERVER_SOURCE.equalsIgnoreCase(source)
                    && (source == null || !serviceNicks.contains(source.toLowerCase(Locale.ROOT)))) {
                throw new IllegalArgumentException("api.commands." + name
                        + ".source must be \"server\" or an enabled service nick");
            }
            Map<String, ApiConfig.ParamConfig> params = new java.util.LinkedHashMap<>();
            if (command.containsKey("params")) {
                JsonObject configuredParams = requiredObject(command, "params");
                for (String paramName : configuredParams.keySet()) {
                    JsonObject param = requiredObject(configuredParams, paramName);
                    boolean multiword = optionalBoolean(param, "multiword", false);
                    String regex = param.containsKey("pattern")
                            ? requiredString(param, "pattern") : (multiword ? ".{1,400}" : "\\S{1,255}");
                    com.google.re2j.Pattern pattern;
                    try {
                        pattern = com.google.re2j.Pattern.compile(regex);
                    } catch (com.google.re2j.PatternSyntaxException ex) {
                        throw new IllegalArgumentException("api.commands." + name + ".params." + paramName
                                + ".pattern is not a valid regular expression", ex);
                    }
                    params.put(paramName, new ApiConfig.ParamConfig(paramName,
                            param.containsKey("description") ? requiredString(param, "description") : "",
                            multiword, pattern));
                }
            }
            commands.put(name, new ApiConfig.CommandConfig(name,
                    command.containsKey("description") ? requiredString(command, "description") : "",
                    source, requiredString(command, "template"), params));
        }
        return commands;
    }

    private static Map<String, Set<String>> apiServiceFunctions(
            JsonObject api, Set<String> serviceNicks, Map<String, String> serviceAliases) {
        Map<String, Set<String>> result = new java.util.LinkedHashMap<>();
        if (!api.containsKey("services")) {
            return result;
        }
        JsonObject configured = requiredObject(api, "services");
        for (String nick : configured.keySet()) {
            String nickKey = nick.toLowerCase(Locale.ROOT);
            String targetNick = serviceNicks.contains(nickKey) ? nickKey : serviceAliases.get(nickKey);
            if (targetNick == null) {
                throw new IllegalArgumentException("api.services." + nick + " is not an enabled service");
            }
            if (!(configured.get(nick) instanceof JsonArray names)) {
                throw new IllegalArgumentException("api.services." + nick + " must be an array of function names");
            }
            Set<String> functions = new HashSet<>(result.getOrDefault(targetNick, Set.of()));
            for (JsonValue name : names) {
                if (!(name instanceof jakarta.json.JsonString string)
                        || !(string.getString().equals(ApiConfig.ALL_FUNCTIONS)
                                || string.getString().matches("[a-z][a-z0-9_]{0,31}"))) {
                    throw new IllegalArgumentException(
                            "api.services." + nick + " entries must be function names or \"*\"");
                }
                functions.add(string.getString());
            }
            result.put(targetNick, Set.copyOf(functions));
        }
        return result;
    }

    private static boolean optionalBoolean(JsonObject object, String name, boolean defaultValue) {
        JsonValue value = object.get(name);
        if (value == null) {
            return defaultValue;
        }
        if (value.getValueType() != JsonValue.ValueType.TRUE
                && value.getValueType() != JsonValue.ValueType.FALSE) {
            throw new IllegalArgumentException(name + " must be a boolean");
        }
        return object.getBoolean(name);
    }

    private static int optionalPort(JsonObject object, String name, int defaultValue) {
        JsonValue value = object.get(name);
        if (value == null) {
            return defaultValue;
        }
        if (value.getValueType() != JsonValue.ValueType.NUMBER) {
            throw new IllegalArgumentException(name + " must be a number");
        }
        int port = object.getInt(name);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(name + " must be between 1 and 65535");
        }
        return port;
    }

    private static Map<String, String> databaseOptions(JsonObject root) {
        if (!root.containsKey("database")) {
            return Map.of();
        }
        JsonObject database = root.getJsonObject("database");
        Map<String, String> options = new java.util.HashMap<>();
        for (String key : List.of("type", "path", "url", "username", "password")) {
            JsonValue value = database.get(key);
            if (value == null) {
                continue;
            }
            if (value.getValueType() != JsonValue.ValueType.STRING) {
                throw new IllegalArgumentException("database." + key + " must be a string");
            }
            options.put(key, database.getString(key));
        }
        return options;
    }

    private static JsonObject requiredObject(JsonObject object, String name) {
        JsonObject value = object.getJsonObject(name);
        if (value == null) {
            throw new IllegalArgumentException(name + " must be a JSON object");
        }
        return value;
    }

    private static String requiredString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value.getValueType() != JsonValue.ValueType.STRING) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        String result = object.getString(name);
        if (result.isBlank() || result.indexOf('\r') >= 0 || result.indexOf('\n') >= 0) {
            throw new IllegalArgumentException(name + " must not be blank or contain line breaks");
        }
        return result;
    }

    private static String optionalString(JsonObject object, String name, String defaultValue) {
        if (!object.containsKey(name)) {
            return defaultValue;
        }
        JsonValue value = object.get(name);
        if (value == null || value.getValueType() != JsonValue.ValueType.STRING) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        String result = object.getString(name);
        validateServiceChannel(result);
        return result;
    }

    private static final Set<String> RESERVED_SERVICE_KEYS =
            Set.of("type", "nick", "ident", "account", "description", "enabled", "storage");

    private static Map<String, String> serviceOptions(JsonObject service) {
        java.util.Map<String, String> options = new java.util.HashMap<>();
        for (Map.Entry<String, JsonValue> entry : service.entrySet()) {
            if (RESERVED_SERVICE_KEYS.contains(entry.getKey())) {
                continue;
            }
            JsonValue value = entry.getValue();
            switch (value.getValueType()) {
                case STRING -> options.put(entry.getKey(), ((jakarta.json.JsonString) value).getString());
                case NUMBER, TRUE, FALSE -> options.put(entry.getKey(), value.toString());
                default -> throw new IllegalArgumentException(
                        "service option " + entry.getKey() + " must be a string, number or boolean");
            }
        }
        JsonObject storage = service.getJsonObject("storage");
        if (storage == null) {
            if (service.containsKey("storage")) {
                throw new IllegalArgumentException("service storage must be a JSON object");
            }
            return Map.copyOf(options);
        }
        for (String key : List.of("type", "path", "url", "username", "password")) {
            JsonValue value = storage.get(key);
            if (value == null) {
                continue;
            }
            if (value.getValueType() != JsonValue.ValueType.STRING) {
                throw new IllegalArgumentException("service storage." + key + " must be a string");
            }
            options.put("storage." + key, storage.getString(key));
        }
        return Map.copyOf(options);
    }

    private static void validateServiceChannel(String channel) {
        if (channel == null) {
            throw new IllegalArgumentException("serviceChannel must be a valid P10 channel name");
        }
        if (channel.isEmpty()) {
            return;
        }
        if (!(channel.startsWith("#") || channel.startsWith("+"))
                || channel.length() < 2
                || channel.chars().anyMatch(character -> Character.isWhitespace(character)
                        || Character.isISOControl(character) || character == ',' || character == ':')) {
            throw new IllegalArgumentException("serviceChannel must be a valid P10 channel name");
        }
    }

    private static int requiredPort(JsonObject connection) {
        JsonValue value = connection.get("port");
        if (value == null || value.getValueType() != JsonValue.ValueType.NUMBER) {
            throw new IllegalArgumentException("connection.port must be a number");
        }
        int port = connection.getInt("port");
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("connection.port must be between 1 and 65535");
        }
        return port;
    }

    private static void requireToken(String value, String name) {
        if (value.chars().anyMatch(character -> Character.isWhitespace(character)
                || Character.isISOControl(character) || character == ':')) {
            throw new IllegalArgumentException(name + " must be a protocol token");
        }
    }
}
