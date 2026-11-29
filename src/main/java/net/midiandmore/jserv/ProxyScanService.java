package net.midiandmore.jserv;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Open proxy scanner; ported from the newserv proxyscan module. Every new client address is probed for the
 * proxy types in {@code scans}; hosts that relay a connection back to the built-in listener are G-Lined.
 * Scans run in worker threads and never touch the network state: the workers only report detections, which
 * the service thread handles from its timer.
 */
public final class ProxyScanService implements P10Service {
    private static final Logger LOG = Logger.getLogger(ProxyScanService.class.getName());

    static final int CLASS_NORMAL = 0;
    static final int CLASS_CHECK = 1;
    static final int CLASS_PASS2 = 2;
    static final int CLASS_PASS3 = 3;
    static final int CLASS_PASS4 = 4;

    private static final String DEFAULT_SCANS = "http:8080,http:8118,http:80,http:6588,http:8000,http:3128,"
            + "http:3802,http:5490,http:7441,http:808,http:3332,http:2282,http:1644,http:8081,http:443,"
            + "http:1337,http:8888,http:8008,http:6515,http:27977,socks4:1080,socks5:1080,socks4:1180,"
            + "socks5:1180,socks4:9999,socks5:9999,wingate:23,cisco:23,http:63809,http:63000,direct:6666,"
            + "direct:6667,direct:6668,direct:6669,router:3128,socks5:45554,ext:0";
    private static final long RETRY_DELAY = 300;
    private static final long RECHECK_DELAY = 1800;
    private static final long SHORT_GLINE = 600;
    private static final long SAVE_INTERVAL = 3600;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd/MM/yy HH:mm 'GMT'")
            .withZone(ZoneOffset.UTC);

    private static final List<ServiceCommandHelp.Command> COMMANDS = List.of(
            new ServiceCommandHelp.Command("HELP", "HELP [command]", "Show this command list or command details."),
            new ServiceCommandHelp.Command("SHOWCOMMANDS", "SHOWCOMMANDS", "List commands and descriptions."),
            new ServiceCommandHelp.Command("STATUS", "STATUS", "Show scan statistics."),
            new ServiceCommandHelp.Command("LISTOPEN", "LISTOPEN",
                    "List the open proxies found since the rescan interval began."),
            new ServiceCommandHelp.Command("SAVE", "SAVE", "Save the cache of scanned hosts."),
            new ServiceCommandHelp.Command("SPEW", "SPEW <ip>", "Show the previous detections for an address."),
            new ServiceCommandHelp.Command("SHOWKILL", "SHOWKILL <id>", "Show a detection by its G-Line ID."),
            new ServiceCommandHelp.Command("SCAN", "SCAN <ip>", "Force a scan of a single address."),
            new ServiceCommandHelp.Command("SCANFILE", "SCANFILE",
                    "Scan the addresses and ports listed in the scan file (one \"ip port\" per line)."),
            new ServiceCommandHelp.Command("SCANNICKS", "SCANNICKS <search>",
                    "Scan every user matching a nick search such as (host *.example.com)."));

    private static final class ScanSpec {
        private final ProxyScanner.Type type;
        private final int port;
        private final AtomicInteger hits = new AtomicInteger();

        private ScanSpec(ProxyScanner.Type type, int port) {
            this.type = type;
            this.port = port;
        }
    }

    private record Probe(String ip, ScanSpec spec, int scanClass, long when) {
    }

    private record Detection(String ip, ScanSpec spec) {
    }

    private static final class FoundProxy {
        private final ProxyScanner.Type type;
        private final int port;

        private FoundProxy(ProxyScanner.Type type, int port) {
            this.type = type;
            this.port = port;
        }
    }

    private static final class CacheHost {
        private long lastScan;
        private final List<FoundProxy> proxies = new ArrayList<>();
        private long glineId;
        private long lastGline;

        private CacheHost(long lastScan) {
            this.lastScan = lastScan;
        }
    }

    private record ExtraScan(TrustCidr cidr, int port) {
    }

    /** Normal scans in arrival order plus scans waiting for a given time. */
    private final class ScanQueue {
        private final ArrayDeque<Probe> normal = new ArrayDeque<>();
        private final PriorityQueue<Probe> timed = new PriorityQueue<>(Comparator.comparingLong(Probe::when));
        private long dropped;

        private synchronized void add(Probe probe) {
            if (probe.when() <= 0) {
                if (normal.size() >= maxQueue) {
                    dropped++;
                    return;
                }
                normal.add(probe);
            } else {
                timed.add(probe);
            }
            notifyAll();
        }

        private synchronized Probe take() throws InterruptedException {
            if (!running) {
                return null;
            }
            long now = Instant.now().getEpochSecond();
            if (ready) {
                if (!timed.isEmpty() && timed.peek().when() <= now) {
                    return timed.poll();
                }
                if (!normal.isEmpty()) {
                    return normal.poll();
                }
            }
            wait(1000);
            return null;
        }

        private synchronized int normalSize() {
            return normal.size();
        }

        private synchronized int timedSize() {
            return timed.size();
        }

        private synchronized long dropped() {
            return dropped;
        }

        private synchronized void wake() {
            notifyAll();
        }
    }

    private final ServiceDefinition definition;
    private final Database database;
    private final GlineStore glines;
    private final Map<String, String> options;
    private final List<ScanSpec> scans = new ArrayList<>();
    private final List<ExtraScan> extraScans = new ArrayList<>();
    private final Map<String, CacheHost> cache = new HashMap<>();
    private final ConcurrentLinkedQueue<Detection> detections = new ConcurrentLinkedQueue<>();
    private final ScanQueue queue = new ScanQueue();
    private final List<Thread> threads = new ArrayList<>();
    private final List<ServerSocket> listeners = new ArrayList<>();
    private final AtomicInteger activeScans = new AtomicInteger();
    private final AtomicLong scansDone = new AtomicLong();
    private final AtomicLongArray hitsByClass = new AtomicLongArray(5);
    private final AtomicLongArray scansByClass = new AtomicLongArray(5);
    private final long startedAt = Instant.now().getEpochSecond();
    private final ProxyScanner.Config scanner;
    private final int maxScans;
    private final int maxQueue;
    private final long cleanInterval;
    private final long dirtyInterval;
    private final long glineDuration;
    private final String url;
    private final Path scanFile;
    private volatile boolean running = true;
    private volatile boolean ready;
    private long glinedHosts;
    private long nextSave = Instant.now().getEpochSecond() + SAVE_INTERVAL;
    private long rateCheckedAt = startedAt;
    private long rateCheckedCount;
    private long scansPerMinute;

    public ProxyScanService(ServiceDefinition definition, Database database) {
        this.definition = definition;
        this.options = definition.options();
        this.database = database;
        this.glines = database == null ? null : GlineStore.shared(database);
        this.maxScans = Math.max(1, number("maxscans", 200));
        this.maxQueue = Math.max(1000, number("maxqueue", 100000));
        this.cleanInterval = Math.max(60, number("rescaninterval", 3600));
        this.dirtyInterval = cleanInterval * 7;
        this.glineDuration = Math.max(60, number("glineDuration", 43200));
        this.url = options.getOrDefault("url", "").trim();
        this.scanFile = Path.of(options.getOrDefault("scanFile", "data/doscan.txt"));
        String ipv4 = options.getOrDefault("ipv4", "").trim();
        String ipv6 = options.getOrDefault("ipv6", "").trim();
        this.scanner = new ProxyScanner.Config(ipv4, ipv6, number("port", 9999),
                options.getOrDefault("magic", ":proxyscan.jserv 451 * :Register first."),
                options.getOrDefault("exthost", "").trim(), number("extport", 0),
                Math.max(1, number("timeout", 60)) * 1000);
        if (database != null) {
            createTables();
            loadCache();
        }
        loadExtraScans(Path.of(options.getOrDefault("portsFile", "data/ports.txt")));
        if (!validAddress(ipv4, 4)) {
            LOG.warning("ProxyScan needs the option ipv4 (the address proxies connect back to); scanning is off");
            running = false;
            return;
        }
        boolean v6 = validAddress(ipv6, 16);
        parseScans(options.getOrDefault("scans", DEFAULT_SCANS), v6);
        startListener(options.getOrDefault("bind4", ipv4), "IPv4");
        if (v6) {
            startListener(options.getOrDefault("bind6", ipv6), "IPv6");
        }
        for (int index = 0; index < maxScans; index++) {
            Thread worker = new Thread(this::work, "proxyscan-" + index);
            worker.setDaemon(true);
            threads.add(worker);
            worker.start();
        }
    }

    private int number(String key, int fallback) {
        try {
            return Integer.parseInt(options.getOrDefault(key, "").trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static boolean validAddress(String text, int length) {
        return TrustCidr.parse(text).filter(cidr -> cidr.network().length == length
                && cidr.prefixLength() == length * 8).isPresent();
    }

    private void parseScans(String list, boolean ipv6) {
        for (String entry : list.split("[,\\s]+")) {
            String[] parts = entry.split(":", 2);
            if (parts.length != 2) {
                continue;
            }
            ProxyScanner.Type[] types = ProxyScanner.typesByName(parts[0]).orElse(null);
            int port;
            try {
                port = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ex) {
                port = -1;
            }
            if (types == null || port < 0 || port > 65535) {
                LOG.log(Level.WARNING, "Ignoring invalid ProxyScan scan {0}", entry);
                continue;
            }
            for (ProxyScanner.Type type : types) {
                boolean usable = (ipv6 || !type.needsIpv6())
                        && (type != ProxyScanner.Type.EXT || !scanner.extHost().isBlank() && scanner.extPort() > 0);
                if (usable && (port > 0 || type == ProxyScanner.Type.EXT)) {
                    scans.add(new ScanSpec(type, port));
                }
            }
        }
    }

    private void startListener(String bind, String family) {
        try {
            ServerSocket socket = new ServerSocket(scanner.listenPort(), 500, InetAddress.getByName(bind));
            listeners.add(socket);
            Thread thread = new Thread(() -> listen(socket), "proxyscan-listener-" + family);
            thread.setDaemon(true);
            thread.start();
            LOG.log(Level.INFO, "ProxyScan listening on {0}:{1}",
                    new Object[] {bind, Integer.toString(scanner.listenPort())});
        } catch (IOException ex) {
            LOG.log(Level.SEVERE, "ProxyScan cannot listen on " + bind + ":" + scanner.listenPort(), ex);
        }
    }

    private void listen(ServerSocket server) {
        byte[] magic = scanner.magicBytes();
        while (running && !server.isClosed()) {
            try (Socket client = server.accept()) {
                client.setSoTimeout(2000);
                client.getOutputStream().write(magic);
                client.getOutputStream().flush();
            } catch (IOException ex) {
                // A scan that goes away early, or the listener being closed.
            }
        }
    }

    // ------------------------------------------------------------------ workers

    private void work() {
        while (running) {
            Probe probe;
            try {
                probe = queue.take();
            } catch (InterruptedException ex) {
                return;
            }
            if (probe == null) {
                continue;
            }
            activeScans.incrementAndGet();
            try {
                ProxyScanner.Result result = ProxyScanner.probe(scanner, probe.ip(), probe.spec().type,
                        probe.spec().port);
                finish(probe, result);
            } catch (RuntimeException ex) {
                LOG.log(Level.WARNING, "ProxyScan probe failed", ex);
            } finally {
                activeScans.decrementAndGet();
            }
        }
    }

    private void finish(Probe probe, ProxyScanner.Result result) {
        scansDone.incrementAndGet();
        scansByClass.incrementAndGet(probe.scanClass());
        if (result.open()) {
            hitsByClass.incrementAndGet(probe.scanClass());
            probe.spec().hits.incrementAndGet();
            detections.add(new Detection(probe.ip(), probe.spec()));
            return;
        }
        long retry = Instant.now().getEpochSecond() + RETRY_DELAY;
        int next = switch (probe.scanClass()) {
            case CLASS_CHECK -> CLASS_PASS2;
            case CLASS_NORMAL -> result.requested() ? CLASS_PASS2 : -1;
            case CLASS_PASS2 -> CLASS_PASS3;
            case CLASS_PASS3 -> CLASS_PASS4;
            default -> -1;
        };
        if (next > 0) {
            queue.add(new Probe(probe.ip(), probe.spec(), next, retry));
        }
    }

    // ---------------------------------------------------------------- scheduling

    @Override
    public synchronized void onNetworkEvent(ServiceContext context, P10Event event) {
        if (event instanceof P10Event.ServerLinked) {
            ready = true;
            queue.wake();
        } else if (event instanceof P10Event.UserIntroduced introduced) {
            newUser(context, introduced.user());
        }
    }

    @Override
    public synchronized void onTimer(ServiceContext context) {
        Detection detection;
        while ((detection = detections.poll()) != null) {
            detected(context, detection);
        }
        long now = Instant.now().getEpochSecond();
        if (now - rateCheckedAt >= 60) {
            long done = scansDone.get();
            scansPerMinute = (done - rateCheckedCount) * 60 / (now - rateCheckedAt);
            rateCheckedCount = done;
            rateCheckedAt = now;
        }
        if (now >= nextSave) {
            nextSave = now + SAVE_INTERVAL;
            saveCache();
        }
    }

    private void newUser(ServiceContext context, P10User user) {
        if (scans.isEmpty() || user.serverNumeric().equals(context.serverNumeric()) || user.modes().contains('k')
                || !scannable(user.ipAddress())) {
            return;
        }
        String ip = user.ipAddress();
        long now = Instant.now().getEpochSecond();
        for (ExtraScan extra : extraScans) {
            if (extra.cidr().contains(ip)) {
                for (ProxyScanner.Type type : List.of(ProxyScanner.Type.SOCKS4, ProxyScanner.Type.SOCKS5_V4,
                        ProxyScanner.Type.SOCKS5_V6, ProxyScanner.Type.HTTP_V4, ProxyScanner.Type.HTTP_V6)) {
                    if (!type.needsIpv6() || !scanner.ipv6().isBlank()) {
                        queue.add(new Probe(ip, new ScanSpec(type, extra.port()), CLASS_NORMAL, now));
                    }
                }
            }
        }
        CacheHost host = cached(ip, now);
        if (host == null) {
            cache.put(ip, new CacheHost(now));
            for (ScanSpec spec : scans) {
                queue.add(new Probe(ip, spec, CLASS_NORMAL, 0));
            }
            return;
        }
        if (host.proxies.isEmpty() || now < host.lastScan + RECHECK_DELAY) {
            return;
        }
        for (ScanSpec spec : scans) {
            boolean known = host.proxies.stream()
                    .anyMatch(found -> found.type == spec.type && found.port == spec.port);
            if (!known) {
                queue.add(new Probe(ip, spec, CLASS_NORMAL, 0));
            }
        }
        for (FoundProxy found : host.proxies) {
            scans.stream().filter(spec -> spec.type == found.type && spec.port == found.port).findFirst()
                    .ifPresent(spec -> queue.add(new Probe(ip, spec, CLASS_CHECK, now)));
        }
        String mask = glineMask(context, ip);
        if (mask != null) {
            AutoGline.set(context, glines, "proxyscan", mask, SHORT_GLINE, reason(host.glineId));
        }
        host.lastScan = now;
        host.proxies.clear();
        host.glineId = 0;
    }

    private CacheHost cached(String ip, long now) {
        CacheHost host = cache.get(ip);
        if (host != null && host.lastScan < now - (host.proxies.isEmpty() ? cleanInterval : dirtyInterval)) {
            cache.remove(ip);
            return null;
        }
        return host;
    }

    private void detected(ServiceContext context, Detection detection) {
        long now = Instant.now().getEpochSecond();
        CacheHost host = cached(detection.ip(), now);
        if (host == null) {
            host = new CacheHost(now);
            cache.put(detection.ip(), host);
        }
        ScanSpec spec = detection.spec();
        if (host.proxies.stream().noneMatch(found -> found.type == spec.type && found.port == spec.port)) {
            host.proxies.add(new FoundProxy(spec.type, spec.port));
        }
        boolean fresh = host.glineId == 0 || now >= host.lastGline + scanner.timeoutMillis() / 1000;
        if (fresh) {
            host.lastGline = now;
            glinedHosts++;
        }
        logDetection(host, detection.ip(), now);
        if (fresh) {
            String mask = glineMask(context, detection.ip());
            LOG.log(Level.INFO, "Found open proxy on host {0} ({1}:{2})",
                    new Object[] {detection.ip(), spec.type.label(), Integer.toString(spec.port)});
            if (mask != null) {
                AutoGline.set(context, glines, "proxyscan", mask, glineDuration, reason(host.glineId));
            } else {
                LOG.log(Level.WARNING, "No usable G-Line mask for the open proxy {0}", detection.ip());
            }
        }
    }

    private String reason(long id) {
        return "Open Proxy" + (url.isEmpty() ? "" : ", see " + url) + " - ID: " + id;
    }

    /** IPv4 hosts are G-Lined by address; other addresses need an online user whose host can be used. */
    private static String glineMask(ServiceContext context, String ip) {
        if (GlineStore.parseCidr(ip) != null) {
            return "*@" + ip;
        }
        return context.networkState().users().stream()
                .filter(user -> ip.equals(user.ipAddress()) && user.host().indexOf(':') < 0)
                .map(user -> "*@" + user.host()).findFirst().orElse(null);
    }

    /** Whether the address belongs to a public host that can be probed. */
    static boolean scannable(String ip) {
        TrustCidr cidr = TrustCidr.parse(ip).filter(parsed -> parsed.prefixLength() == parsed.network().length * 8)
                .orElse(null);
        if (cidr == null) {
            return false;
        }
        byte[] bytes = cidr.network();
        try {
            InetAddress address = InetAddress.getByAddress(bytes);
            boolean unique = bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
            return !(address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || address.isMulticastAddress() || unique
                    || bytes.length == 4 && bytes[0] == 0);
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------- storage

    private void createTables() {
        try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_proxyscan_openproxies ("
                    + "id " + database.autoIncrementKey() + ", ip VARCHAR(64) NOT NULL, ts BIGINT NOT NULL, "
                    + "found VARCHAR(512) NOT NULL)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS jserv_proxyscan_openproxies_ip "
                    + "ON jserv_proxyscan_openproxies (ip)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS jserv_proxyscan_hosts ("
                    + "ip VARCHAR(64) PRIMARY KEY, lastscan BIGINT NOT NULL, glineid BIGINT NOT NULL DEFAULT 0, "
                    + "lastgline BIGINT NOT NULL DEFAULT 0, found VARCHAR(512) NOT NULL DEFAULT '')");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to open ProxyScan storage", ex);
        }
    }

    private void loadCache() {
        long now = Instant.now().getEpochSecond();
        try (Connection connection = database.open(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT ip, lastscan, glineid, lastgline, found FROM jserv_proxyscan_hosts")) {
            while (rows.next()) {
                CacheHost host = new CacheHost(rows.getLong(2));
                host.glineId = rows.getLong(3);
                host.lastGline = rows.getLong(4);
                for (String entry : rows.getString(5).split(" ")) {
                    String[] parts = entry.split(":", 2);
                    if (parts.length == 2) {
                        try {
                            ProxyScanner.Type type = ProxyScanner.Type.valueOf(parts[0]);
                            host.proxies.add(new FoundProxy(type, Integer.parseInt(parts[1])));
                        } catch (IllegalArgumentException ex) {
                            // Entry from a different version; the host is simply rescanned.
                        }
                    }
                }
                if (host.lastScan >= now - (host.proxies.isEmpty() ? cleanInterval : dirtyInterval)) {
                    cache.put(rows.getString(1), host);
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to load the ProxyScan host cache", ex);
        }
    }

    private synchronized void saveCache() {
        if (database == null) {
            return;
        }
        long now = Instant.now().getEpochSecond();
        cache.values().removeIf(host -> host.lastScan < now - (host.proxies.isEmpty() ? cleanInterval : dirtyInterval));
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try (Statement delete = connection.createStatement();
                 PreparedStatement insert = connection.prepareStatement("INSERT INTO jserv_proxyscan_hosts "
                         + "(ip, lastscan, glineid, lastgline, found) VALUES (?, ?, ?, ?, ?)")) {
                delete.executeUpdate("DELETE FROM jserv_proxyscan_hosts");
                for (Map.Entry<String, CacheHost> entry : cache.entrySet()) {
                    CacheHost host = entry.getValue();
                    StringBuilder found = new StringBuilder();
                    for (FoundProxy proxy : host.proxies) {
                        found.append(found.length() == 0 ? "" : " ").append(proxy.type.name()).append(':')
                                .append(proxy.port);
                    }
                    insert.setString(1, entry.getKey());
                    insert.setLong(2, host.lastScan);
                    insert.setLong(3, host.glineId);
                    insert.setLong(4, host.lastGline);
                    insert.setString(5, found.toString());
                    insert.addBatch();
                }
                insert.executeBatch();
                connection.commit();
            } catch (SQLException ex) {
                connection.rollback();
                throw ex;
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to save the ProxyScan host cache", ex);
        }
    }

    private void logDetection(CacheHost host, String ip, long now) {
        StringBuilder found = new StringBuilder();
        for (FoundProxy proxy : host.proxies) {
            String entry = proxy.type.label() + ":" + proxy.port + " ";
            if (found.length() + entry.length() > 200) {
                break;
            }
            found.append(entry);
        }
        if (database == null) {
            host.glineId = Math.max(host.glineId, 1);
            return;
        }
        try (Connection connection = database.open()) {
            if (host.glineId == 0) {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO jserv_proxyscan_openproxies (ip, ts, found) VALUES (?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    insert.setString(1, ip);
                    insert.setLong(2, now);
                    insert.setString(3, found.toString());
                    insert.executeUpdate();
                    try (ResultSet keys = insert.getGeneratedKeys()) {
                        host.glineId = keys.next() ? keys.getLong(1) : 1;
                    }
                }
            } else {
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE jserv_proxyscan_openproxies SET found = ? WHERE id = ?")) {
                    update.setString(1, found.toString());
                    update.setLong(2, host.glineId);
                    update.executeUpdate();
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to log the open proxy " + ip, ex);
            host.glineId = Math.max(host.glineId, 1);
        }
    }

    private void loadExtraScans(Path file) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) {
                    continue;
                }
                try {
                    int port = Integer.parseInt(parts[1]);
                    TrustCidr cidr = TrustCidr.parse(parts[0]).orElse(null);
                    if (cidr != null && port > 0 && port <= 65535) {
                        extraScans.add(new ExtraScan(cidr, port));
                    }
                } catch (NumberFormatException ex) {
                    // Not an "ip port" line.
                }
            }
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Unable to read the ProxyScan ports file " + file, ex);
        }
    }

    // ------------------------------------------------------------------ commands

    @Override
    public synchronized void onMessage(ServiceContext context, String sourceNumeric, String sourceNick,
            String message) {
        P10User user = context.networkState().userByNumeric(sourceNumeric).orElse(null);
        String text = message.trim();
        if (user == null || text.isEmpty()) {
            return;
        }
        if (!user.modes().contains('o')) {
            context.notice(sourceNumeric, "Only IRC operators may use this service.");
            return;
        }
        String[] args = text.split("\\s+", 2);
        String command = args[0].toUpperCase(Locale.ROOT);
        String rest = args.length > 1 ? args[1].trim() : "";
        Reply reply = line -> context.notice(sourceNumeric, line);
        switch (command) {
            case "HELP" -> {
                if (rest.isEmpty()) {
                    ServiceCommandHelp.showCommands(context, sourceNumeric, "ProxyScan", COMMANDS,
                            line -> reply.say(line));
                } else {
                    ServiceCommandHelp.help("ProxyScan", COMMANDS, rest.split("\\s+")[0], line -> reply.say(line));
                }
            }
            case "SHOWCOMMANDS" -> ServiceCommandHelp.showCommands(context, sourceNumeric, "ProxyScan", COMMANDS,
                    line -> reply.say(line));
            case "STATUS" -> status(reply);
            case "LISTOPEN" -> listOpen(reply);
            case "SAVE" -> {
                reply.say("Saving cached hosts...");
                saveCache();
                reply.say("Done.");
            }
            case "SPEW" -> spew(reply, rest);
            case "SHOWKILL" -> showKill(reply, rest);
            case "SCAN" -> scan(reply, rest);
            case "SCANFILE" -> scanFile(reply);
            case "SCANNICKS" -> scanNicks(context, reply, rest);
            default -> reply.say("Unknown command.");
        }
    }

    private interface Reply {
        void say(String line);
    }

    private void status(Reply reply) {
        long now = Instant.now().getEpochSecond();
        reply.say("Service uptime: " + (now - startedAt) / 86400 + "d " + (now - startedAt) / 3600 % 24 + "h "
                + (now - startedAt) / 60 % 60 + "m");
        reply.say("Total scans completed:  " + scansDone.get());
        reply.say("Total hosts glined:     " + glinedHosts);
        reply.say("Scan types:             " + scans.size() + " (" + extraScans.size() + " extra port entries)");
        reply.say("Currently active scans: " + activeScans.get() + "/" + maxScans);
        reply.say("Processing speed:       " + scansPerMinute + " scans per minute");
        reply.say("Normal queued scans:    " + queue.normalSize() + (queue.dropped() > 0
                ? " (" + queue.dropped() + " dropped)" : ""));
        reply.say("Timed queued scans:     " + queue.timedSize());
        long dirty = cache.values().stream().filter(host -> !host.proxies.isEmpty()).count();
        reply.say("'Clean' cached hosts:   " + (cache.size() - dirty));
        reply.say("'Dirty' cached hosts:   " + dirty);
        for (int scanClass = 0; scanClass < 5; scanClass++) {
            long total = scansByClass.get(scanClass);
            reply.say(String.format(Locale.ROOT, "Open proxies, class %d:  %d/%d (%.2f%%)", scanClass,
                    hitsByClass.get(scanClass), total, total == 0 ? 0.0 : hitsByClass.get(scanClass) * 100.0 / total));
        }
        long total = scans.stream().mapToLong(spec -> spec.hits.get()).sum();
        reply.say("Scan type    Port  Detections");
        scans.stream().sorted(Comparator.comparingInt((ScanSpec spec) -> spec.hits.get())).forEach(spec ->
                reply.say(String.format(Locale.ROOT, "%-12s %-5d %d (%.2f%%)", spec.type.label(), spec.port,
                        spec.hits.get(), total == 0 ? 0.0 : spec.hits.get() * 100.0 / total)));
        reply.say("End of list.");
    }

    private void listOpen(Reply reply) {
        query(reply, "SELECT 0, ip, ts, found FROM jserv_proxyscan_openproxies WHERE ts > ? ORDER BY ts LIMIT 500",
                Instant.now().getEpochSecond() - cleanInterval, null, false);
    }

    private void spew(Reply reply, String argument) {
        String ip = TrustCidr.canonicalAddress(argument).orElse(null);
        if (ip == null || argument.contains("/")) {
            reply.say("Usage: spew <ip>");
            return;
        }
        query(reply, "SELECT id, ip, ts, found FROM jserv_proxyscan_openproxies WHERE ip = ? "
                + "ORDER BY ts DESC LIMIT 10", 0, ip, true);
    }

    private void showKill(Reply reply, String argument) {
        try {
            long id = Long.parseLong(argument.trim());
            query(reply, "SELECT id, ip, ts, found FROM jserv_proxyscan_openproxies WHERE id = ?", id, null, true);
        } catch (NumberFormatException ex) {
            reply.say("Usage: showkill <id>");
        }
    }

    private void query(Reply reply, String sql, long number, String text, boolean withId) {
        if (database == null) {
            reply.say("No database is available.");
            return;
        }
        reply.say(withId ? String.format(Locale.ROOT, "%-5s %-20s %-22s %s", "ID", "IP", "Found at", "What was open")
                : String.format(Locale.ROOT, "%-20s %-22s %s", "IP", "Found at", "What was open"));
        try (Connection connection = database.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            if (text != null) {
                statement.setString(1, text);
            } else {
                statement.setLong(1, number);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String time = TIME.format(Instant.ofEpochSecond(rows.getLong(3)));
                    reply.say(withId
                            ? String.format(Locale.ROOT, "%-5d %-20s %-22s %s", rows.getLong(1), rows.getString(2),
                                    time, rows.getString(4))
                            : String.format(Locale.ROOT, "%-20s %-22s %s", rows.getString(2), time,
                                    rows.getString(4)));
                }
            }
        } catch (SQLException ex) {
            LOG.log(Level.WARNING, "Unable to read the ProxyScan detections", ex);
            reply.say("Error loading data.");
            return;
        }
        reply.say("--- End of list ---");
    }

    private void scan(Reply reply, String argument) {
        String ip = argument.contains("/") ? null : TrustCidr.canonicalAddress(argument).orElse(null);
        if (ip == null) {
            reply.say("Usage: scan <ip>");
        } else if (!scannable(ip)) {
            reply.say("You may only scan single public IP addresses.");
        } else if (scans.isEmpty()) {
            reply.say("Scanning is not configured.");
        } else {
            reply.say("Forcing scan of " + ip);
            queueAll(ip);
        }
    }

    private void queueAll(String ip) {
        long now = Instant.now().getEpochSecond();
        for (ScanSpec spec : scans) {
            queue.add(new Probe(ip, spec, CLASS_NORMAL, now));
        }
    }

    private void scanFile(Reply reply) {
        List<String> lines;
        try {
            lines = Files.readAllLines(scanFile, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            reply.say("Unable to open file for reading!");
            return;
        }
        long now = Instant.now().getEpochSecond();
        int count = 0;
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2) {
                continue;
            }
            String ip = parts[0].contains("/") ? null : TrustCidr.canonicalAddress(parts[0]).orElse(null);
            int port;
            try {
                port = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ex) {
                continue;
            }
            if (ip == null || !scannable(ip) || port <= 0 || port > 65535) {
                continue;
            }
            for (ProxyScanner.Type type : scans.stream().map(spec -> spec.type).distinct().toList()) {
                if (type != ProxyScanner.Type.EXT) {
                    queue.add(new Probe(ip, new ScanSpec(type, port), CLASS_NORMAL, now));
                    count++;
                }
            }
        }
        reply.say("Started " + count + " scans...");
    }

    private void scanNicks(ServiceContext context, Reply reply, String search) {
        if (search.isEmpty()) {
            reply.say("Usage: scannicks <search>");
            return;
        }
        NickSearch parsed;
        try {
            parsed = NickSearch.parse(search);
        } catch (NickSearch.ParseException ex) {
            reply.say("Parse error: " + ex.getMessage());
            return;
        }
        int users = 0;
        for (P10User user : context.networkState().users()) {
            if (users < 1000 && !user.serverNumeric().equals(context.serverNumeric()) && scannable(user.ipAddress())
                    && parsed.matches(user, context.networkState())) {
                queueAll(user.ipAddress());
                users++;
            }
        }
        reply.say("proxyscan now scanning: " + users + " nick(s).");
    }

    @Override
    public void close() {
        running = false;
        for (ServerSocket listener : listeners) {
            try {
                listener.close();
            } catch (IOException ex) {
                // Already closed.
            }
        }
        queue.wake();
        threads.forEach(Thread::interrupt);
        saveCache();
    }
}
