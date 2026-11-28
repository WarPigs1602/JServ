package net.midiandmore.jserv;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

public final class Main {
    private record Options(Path config, boolean debug) {
    }

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Options options = parseArgs(args);
        AppConfig config = AppConfig.load(options.config());
        try (Database database = Database.pooledFromOptions(databaseOptions(config))) {
            run(config, options, database);
        }
    }

    private static void run(AppConfig config, Options options, Database database) throws Exception {
        List<P10Link.ServiceBinding> services = createServices(config, database);
        P10Link link = new P10Link(config, services, options.debug());
        link.setTimestampStore(new ChannelTimestampStore(database));
        MailerConfig.load(options.config()).ifPresent(mailer ->
                new MailerWorker(Database.fromOptions(databaseOptions(config)), mailer).start());
        ApiServer apiServer = config.api().enabled()
                ? new ApiServer(config.api(), link.networkState(),
                        services.stream().map(P10Link.ServiceBinding::definition).toList(),
                        new ApiServer.Backend() {
                            @Override
                            public String serverNumeric() {
                                return link.apiServerNumeric();
                            }

                            @Override
                            public java.util.Optional<String> serviceNumeric(String serviceNick) {
                                return link.apiServiceNumeric(serviceNick);
                            }

                            @Override
                            public void sendLine(String line) {
                                link.sendApiLine(line);
                            }

                            @Override
                            public List<ApiFunction> functions(String serviceNick) {
                                return link.apiFunctions(serviceNick);
                            }

                            @Override
                            public jakarta.json.JsonObject call(String serviceNick, String function,
                                    Map<String, List<String>> arguments) {
                                return link.callApiFunction(serviceNick, function, arguments);
                            }
                        })
                : null;
        if (apiServer != null) {
            link.setEventListener(apiServer::publish);
        }
        try (apiServer) {
            link.run();
        }
    }

    static Options parseArgs(String[] args) {
        Path config = Path.of("config.json");
        boolean configProvided = false;
        boolean debug = false;
        for (String arg : args) {
            if ("--debug".equals(arg)) {
                debug = true;
            } else if (arg.startsWith("--") || configProvided) {
                throw new IllegalArgumentException("Unknown or duplicate argument: " + arg);
            } else {
                config = Path.of(arg);
                configProvided = true;
            }
        }
        return new Options(config, debug);
    }

    private static List<P10Link.ServiceBinding> createServices(AppConfig config, Database database) {
        Map<String, P10ServiceFactory> factories = new HashMap<>();
        for (P10ServiceFactory factory : ServiceLoader.load(P10ServiceFactory.class)) {
            P10ServiceFactory previous = factories.putIfAbsent(factory.type(), factory);
            if (previous != null) {
                throw new IllegalStateException("Duplicate P10 service factory type: " + factory.type());
            }
        }

        long trustServiceCount = config.services().stream()
                .filter(definition -> "trusts".equals(definition.type())).count();
        if (trustServiceCount > 1) {
            throw new IllegalArgumentException("Only one TrustServ may be enabled");
        }
        boolean needsXsb = config.services().stream()
                .filter(definition -> "trusts".equals(definition.type()))
                .map(definition -> definition.options().getOrDefault("role", "standalone"))
                .anyMatch(role -> "master".equalsIgnoreCase(role) || "slave".equalsIgnoreCase(role));
        String xsbNick = needsXsb ? TrustReplication.xsbNick(config.serverName()) : "";
        if (needsXsb && config.services().stream()
                .anyMatch(definition -> definition.nick().equalsIgnoreCase(xsbNick))) {
            throw new IllegalArgumentException("A configured service uses the reserved XSB nick: " + xsbNick);
        }
        if (config.services().size() + (needsXsb ? 1 : 0) > P10Link.MAX_SERVICES) {
            throw new IllegalArgumentException("Too many service users for P10 numerics");
        }

        List<P10Link.ServiceBinding> services = new ArrayList<>();
        for (ServiceDefinition definition : config.services()) {
            P10ServiceFactory factory = factories.get(definition.type());
            if (factory == null) {
                throw new IllegalArgumentException("No P10 service factory registered for type: " + definition.type());
            }
            P10Service service = factory.create(definition, database);
            services.add(new P10Link.ServiceBinding(
                    definition, P10Link.serviceNumeric(config.numeric(), services.size()), service));
            if (service instanceof TrustService trustService && trustService.replicationEnabled()) {
                ServiceDefinition xsbDefinition = new ServiceDefinition(
                        "trusts-xsb", xsbNick, "xsb", "XSB",
                        "eXtended service broadcast localuser (v1)");
                services.add(new P10Link.ServiceBinding(xsbDefinition,
                        P10Link.serviceNumeric(config.numeric(), services.size()), new TrustXsbService(trustService)));
            }
        }
        return List.copyOf(services);
    }

    /** Uses the top-level "database" block; falls back to a legacy ChanServ "storage" block. */
    private static Map<String, String> databaseOptions(AppConfig config) {
        if (!config.database().isEmpty()) {
            return config.database();
        }
        for (ServiceDefinition definition : config.services()) {
            Map<String, String> legacy = new HashMap<>();
            definition.options().forEach((key, value) -> {
                if (key.startsWith("storage.")) {
                    legacy.put(key.substring("storage.".length()), value);
                }
            });
            if (!legacy.isEmpty()) {
                return legacy;
            }
        }
        return Map.of();
    }
}
