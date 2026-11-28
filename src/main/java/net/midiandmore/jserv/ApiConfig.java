package net.midiandmore.jserv;

import com.google.re2j.Pattern;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Settings of the management API; see the Management API section of the README. */
record ApiConfig(boolean enabled, int port, String token, String password, TlsConfig tls,
        int rateLimitPerMinute, Map<String, CommandConfig> commands,
        Map<String, Set<String>> serviceFunctions) {
    static final int DEFAULT_PORT = 8088;
    static final int DEFAULT_RATE_LIMIT = 30;
    static final String ALL_FUNCTIONS = "*";
    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("\\{([a-z][a-z0-9_]*)\\}");
    private static final Set<String> BUILT_IN_PLACEHOLDERS = Set.of("server", "source", "now");

    ApiConfig {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("api.port must be between 1 and 65535");
        }
        if (token == null || password == null) {
            throw new IllegalArgumentException("api.token and api.password must not be null");
        }
        if (rateLimitPerMinute < 1 || rateLimitPerMinute > 6000) {
            throw new IllegalArgumentException("api.rateLimitPerMinute must be between 1 and 6000");
        }
        if (commands == null || serviceFunctions == null) {
            throw new IllegalArgumentException("api.commands and api.services must not be null");
        }
        commands = Map.copyOf(commands);
        serviceFunctions = Map.copyOf(serviceFunctions);
        if (enabled) {
            requireSecret("api.token", token, 32, 512);
            requireSecret("api.password", password, 16, 512);
            if (password.equals(token)) {
                throw new IllegalArgumentException("api.password must differ from api.token");
            }
            if (tls == null) {
                throw new IllegalArgumentException("api.tls is required when the API is enabled");
            }
        }
    }

    static ApiConfig disabled() {
        return new ApiConfig(false, DEFAULT_PORT, "", "", null, DEFAULT_RATE_LIMIT, Map.of(), Map.of());
    }

    private static void requireSecret(String name, String value, int minimum, int maximum) {
        if (value.length() < minimum || value.length() > maximum
                || value.chars().anyMatch(character -> character < 0x21 || character > 0x7e)) {
            throw new IllegalArgumentException(
                    name + " must contain at least " + minimum + " printable ASCII characters");
        }
    }

    boolean allows(String serviceNick, String function) {
        Set<String> allowed = serviceFunctions.get(serviceNick.toLowerCase(Locale.ROOT));
        return allowed != null && (allowed.contains(ALL_FUNCTIONS) || allowed.contains(function));
    }

    record TlsConfig(String keystore, String keystorePassword, String keystoreType) {
        TlsConfig {
            if (keystore == null || keystore.isBlank() || keystorePassword == null || keystoreType == null
                    || keystoreType.isBlank()) {
                throw new IllegalArgumentException("api.tls requires keystore and keystorePassword");
            }
        }
    }

    /** A named P10 line template an API client may trigger with validated parameters. */
    record CommandConfig(String name, String description, String source, String template,
            Map<String, ParamConfig> params) {
        static final String SERVER_SOURCE = "server";

        CommandConfig {
            if (name == null || !name.matches("[a-z][a-z0-9_]{0,31}")) {
                throw new IllegalArgumentException(
                        "api.commands names must match [a-z][a-z0-9_]{0,31}: " + name);
            }
            if (description == null || source == null || source.isBlank() || template == null || params == null) {
                throw new IllegalArgumentException("api.commands." + name + " has missing values");
            }
            params = Map.copyOf(params);
            // The source prefix is added by JServ so a command cannot impersonate other users or servers.
            if (!template.matches("[A-Z]{1,12}( [^\\r\\n\\x00]*)?")) {
                throw new IllegalArgumentException("api.commands." + name
                        + ".template must start with an uppercase P10 command and be a single line");
            }
            Set<String> used = new HashSet<>();
            var matcher = PLACEHOLDER.matcher(template);
            while (matcher.find()) {
                String placeholder = matcher.group(1);
                if (!BUILT_IN_PLACEHOLDERS.contains(placeholder) && !params.containsKey(placeholder)) {
                    throw new IllegalArgumentException(
                            "api.commands." + name + " uses unknown placeholder {" + placeholder + "}");
                }
                used.add(placeholder);
            }
            for (ParamConfig param : params.values()) {
                if (!used.contains(param.name())) {
                    throw new IllegalArgumentException(
                            "api.commands." + name + " does not use parameter " + param.name());
                }
                if (param.multiword()) {
                    int trailing = template.indexOf(" :{" + param.name() + "}");
                    if (trailing < 0 || trailing + (" :{" + param.name() + "}").length() != template.length()) {
                        throw new IllegalArgumentException("api.commands." + name + "." + param.name()
                                + " is multiword and must be the final ' :{" + param.name() + "}' of the template");
                    }
                }
            }
        }

        boolean serverSource() {
            return SERVER_SOURCE.equalsIgnoreCase(source);
        }
    }

    record ParamConfig(String name, String description, boolean multiword, Pattern pattern) {
        ParamConfig {
            if (name == null || !name.matches("[a-z][a-z0-9_]{0,31}") || BUILT_IN_PLACEHOLDERS.contains(name)
                    || description == null || pattern == null) {
                throw new IllegalArgumentException("Invalid API command parameter: " + name);
            }
        }
    }
}
