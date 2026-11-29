package net.midiandmore.jserv;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

public final class Main {
    private static final Map<String, Map<String, String>> OPER_SERV_COMMANDS = Map.of(
            "info", Map.ofEntries(
                    Map.entry("version", "VERSION"),
                    Map.entry("network", "NETWORK"),
                    Map.entry("server", "SERVER"),
                    Map.entry("serverlist", "SERVERLIST"),
                    Map.entry("userstats", "USERSTATS"),
                    Map.entry("infochannel", "CHANNEL"),
                    Map.entry("infowhois", "WHOIS")),
            "echo", Map.of("echo", "ECHO"),
            "chanfix", Map.of("fix", "FIX", "score", "SCORE"),
            "nickhistory", Map.of(
                    "history", "HISTORY",
                    "nickwhowas", "WHOWAS"),
            "search", Map.ofEntries(
                    Map.entry("search", "SEARCH"),
                    Map.entry("searchnick", "NICK"),
                    Map.entry("searchchannel", "CHANNEL"),
                    Map.entry("tgroup", "TGROUP"),
                    Map.entry("thastrust", "THASTRUST")),
            "trusts", Map.ofEntries(
                    Map.entry("trustgroupadd", "TRUSTGROUPADD"),
                    Map.entry("trustgroupdel", "TRUSTGROUPDEL"),
                    Map.entry("trustgroupmodify", "TRUSTGROUPMODIFY"),
                    Map.entry("trustadd", "TRUSTADD"),
                    Map.entry("trustdel", "TRUSTDEL"),
                    Map.entry("trusthostmodify", "TRUSTHOSTMODIFY"),
                    Map.entry("trustlist", "TRUSTLIST"),
                    Map.entry("trustspew", "TRUSTSPEW"),
                    Map.entry("trustlog", "TRUSTLOG"),
                    Map.entry("trustloggrep", "TRUSTLOGGREP"),
                    Map.entry("trustcomment", "TRUSTCOMMENT"),
                    Map.entry("trustglinesuggest", "TRUSTGLINESUGGEST"),
                    Map.entry("trustcleanup", "TRUSTCLEANUP"),
                    Map.entry("trustpolicyirc", "TRUSTPOLICYIRC"),
                    Map.entry("trustpolicyauth", "TRUSTPOLICYAUTH"),
                    Map.entry("trustsockets", "TRUSTSOCKETS"),
                    Map.entry("trustresync", "TRUSTRESYNC"),
                    Map.entry("trustforceresync", "TRUSTFORCERESYNC")));

    private record Options(Path config, boolean debug, boolean daemon, Path logFile, Path pidFile) {
    }

    private record MovedService(String nick, P10Service service, Map<String, String> commands) {
    }

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        Options options = parseArgs(args);
        if (options.daemon() && !Daemon.isChild()) {
            long pid;
            try {
                pid = Daemon.launch(List.of(args), options.logFile(), options.pidFile());
            } catch (IllegalStateException ex) {
                System.err.println(ex.getMessage());
                System.exit(1);
                return;
            }
            System.out.println("JServ started in the background (PID " + pid + "), log: " + options.logFile());
            return;
        }
        if (options.pidFile() != null) {
            Daemon.writePidFile(options.pidFile());
        }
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
        boolean daemon = false;
        Path logFile = null;
        Path pidFile = null;
        for (int index = 0; index < args.length; index++) {
            String arg = args[index];
            if ("--debug".equals(arg)) {
                debug = true;
            } else if ("--daemon".equals(arg) || "-d".equals(arg)) {
                daemon = true;
            } else if ("--log-file".equals(arg) || "--pid-file".equals(arg)) {
                if (index + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for " + arg);
                }
                Path value = Path.of(args[++index]);
                if ("--log-file".equals(arg)) {
                    logFile = value;
                } else {
                    pidFile = value;
                }
            } else if (arg.startsWith("-") || configProvided) {
                throw new IllegalArgumentException("Unknown or duplicate argument: " + arg);
            } else {
                config = Path.of(arg);
                configProvided = true;
            }
        }
        if (daemon) {
            logFile = logFile == null ? Path.of("jserv.log") : logFile;
            pidFile = pidFile == null ? Path.of("jserv.pid") : pidFile;
        }
        return new Options(config, debug, daemon, logFile, pidFile);
    }

    private static List<P10Link.ServiceBinding> createServices(AppConfig config, Database database) {
        boolean hasMovedCommands = config.services().stream()
                .anyMatch(definition -> !movedCommands(definition.type()).isEmpty());
        boolean hasOperServ = config.services().stream()
                .anyMatch(definition -> "operserv".equalsIgnoreCase(definition.type()));
        if (hasMovedCommands && !hasOperServ) {
            throw new IllegalArgumentException(
                    "OperServ must be enabled when configuring services whose commands are moved to OperServ");
        }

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
                .filter(definition -> !isInternalCommandBackend(definition.type()))
                .anyMatch(definition -> definition.nick().equalsIgnoreCase(xsbNick))) {
            throw new IllegalArgumentException("A configured service uses the reserved XSB nick: " + xsbNick);
        }
        long registeredServiceCount = config.services().stream()
                .filter(definition -> !isInternalCommandBackend(definition.type()))
                .count();
        if (registeredServiceCount + (needsXsb ? 1 : 0) > P10Link.MAX_SERVICES) {
            throw new IllegalArgumentException("Too many service users for P10 numerics");
        }

        List<P10Link.ServiceBinding> services = new ArrayList<>();
        List<MovedService> movedServices = new ArrayList<>();
        for (ServiceDefinition definition : config.services()) {
            P10ServiceFactory factory = factories.get(definition.type());
            if (factory == null) {
                throw new IllegalArgumentException("No P10 service factory registered for type: " + definition.type());
            }
            P10Service createdService = factory.create(definition, database);
            Map<String, String> commands = movedCommands(definition.type());
            if (!commands.isEmpty()) {
                movedServices.add(new MovedService(definition.nick(), createdService, commands));
            } else {
                services.add(new P10Link.ServiceBinding(
                        definition, P10Link.serviceNumeric(config.numeric(), services.size()), createdService));
            }
            if (createdService instanceof TrustService trustService && trustService.replicationEnabled()) {
                ServiceDefinition xsbDefinition = new ServiceDefinition(
                        "trusts-xsb", xsbNick, "xsb", "XSB",
                        "eXtended service broadcast localuser (v1)");
                services.add(new P10Link.ServiceBinding(xsbDefinition,
                        P10Link.serviceNumeric(config.numeric(), services.size()), new TrustXsbService(trustService)));
            }
        }

        OperServService operServ = services.stream()
                .map(P10Link.ServiceBinding::service)
                .filter(OperServService.class::isInstance)
                .map(OperServService.class::cast)
                .findFirst()
                .orElse(null);
        for (MovedService moved : movedServices) {
            operServ.registerCommandService(moved.nick(), moved.service(), moved.commands());
        }
        return List.copyOf(services);
    }

    private static Map<String, String> movedCommands(String type) {
        return OPER_SERV_COMMANDS.getOrDefault(type.toLowerCase(java.util.Locale.ROOT), Map.of());
    }

    static boolean isInternalCommandBackend(String type) {
        return !movedCommands(type).isEmpty();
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
