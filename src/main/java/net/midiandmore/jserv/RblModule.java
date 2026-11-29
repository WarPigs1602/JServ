package net.midiandmore.jserv;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * LOOKUPRBL and LISTRBL; ported from the newserv rbl module. RBLs are configured as
 * {@code rbl.zonefile.<name>} (zone file path) or {@code rbl.dns.<name>} (DNSBL zone) service options.
 */
final class RblModule implements OperServModule {
    private static final Logger LOG = Logger.getLogger(RblModule.class.getName());
    private static final long REFRESH_SECONDS = 300;
    private static final long DNS_TIMEOUT_SECONDS = 3;
    private static final String ZONEFILE_PREFIX = "rbl.zonefile.";
    private static final String DNS_PREFIX = "rbl.dns.";

    private interface Rbl {
        String name();

        /** Reason text if the address is listed; DNS-based lookups may block for a few seconds. */
        Optional<String> lookup(String address);

        boolean local();

        default void refresh() {
        }
    }

    private record Entry(TrustCidr cidr, String message) {
    }

    private static final class ZoneFile implements Rbl {
        private final String name;
        private final Path path;
        private volatile List<Entry> blacklist = List.of();
        private volatile List<Entry> whitelist = List.of();

        private ZoneFile(String name, Path path) {
            this.name = name;
            this.path = path;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean local() {
            return true;
        }

        @Override
        public void refresh() {
            List<Entry> black = new ArrayList<>();
            List<Entry> white = new ArrayList<>();
            try {
                for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    if (line.isBlank() || line.startsWith("$") || line.startsWith(":")) {
                        continue;
                    }
                    boolean exempt = line.startsWith("!");
                    String[] parts = (exempt ? line.substring(1) : line).trim().split("\\s+", 2);
                    TrustCidr.parse(parts[0]).ifPresent(cidr ->
                            (exempt ? white : black).add(new Entry(cidr, parts.length > 1 ? parts[1] : "")));
                }
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Unable to read RBL zone file " + path, ex);
                return;
            }
            blacklist = List.copyOf(black);
            whitelist = List.copyOf(white);
        }

        @Override
        public Optional<String> lookup(String address) {
            if (whitelist.stream().anyMatch(entry -> entry.cidr().contains(address))) {
                return Optional.empty();
            }
            return blacklist.stream().filter(entry -> entry.cidr().contains(address))
                    .map(Entry::message).findFirst();
        }
    }

    private record Dnsbl(String name, String zone) implements Rbl {
        @Override
        public boolean local() {
            return false;
        }

        @Override
        public Optional<String> lookup(String address) {
            String[] octets = address.split("\\.");
            if (octets.length != 4) {
                return Optional.empty();
            }
            String query = octets[3] + "." + octets[2] + "." + octets[1] + "." + octets[0] + "." + zone;
            try {
                InetAddress answer = CompletableFuture.supplyAsync(() -> {
                    try {
                        return InetAddress.getByName(query);
                    } catch (UnknownHostException ex) {
                        return null;
                    }
                }).get(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return answer == null ? Optional.empty() : Optional.of("listed in " + zone + " ("
                        + answer.getHostAddress() + ")");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (ExecutionException | TimeoutException ex) {
                return Optional.empty();
            }
        }
    }

    private static final List<Spec> COMMANDS = List.of(
            new Spec("lookuprbl", OperServService.NO_OPER, 1,
                    "Usage: lookuprbl <IP>\nLooks up whether RBL records exist for the specified IP address."),
            new Spec("listrbl", OperServService.NO_OPER, 0, "Usage: listrbl\nLists RBLs."));

    private final List<Rbl> rbls = new ArrayList<>();
    private long nextRefresh = Instant.now().getEpochSecond() + REFRESH_SECONDS;

    RblModule(Map<String, String> options) {
        Map<String, String> sorted = new TreeMap<>(options);
        sorted.forEach((key, value) -> {
            if (key.startsWith(ZONEFILE_PREFIX) && key.length() > ZONEFILE_PREFIX.length() && !value.isBlank()) {
                ZoneFile file = new ZoneFile(key.substring(ZONEFILE_PREFIX.length()), Path.of(value));
                file.refresh();
                rbls.add(file);
            } else if (key.startsWith(DNS_PREFIX) && key.length() > DNS_PREFIX.length() && !value.isBlank()) {
                rbls.add(new Dnsbl(key.substring(DNS_PREFIX.length()), value));
            }
        });
    }

    @Override
    public List<Spec> commands() {
        return COMMANDS;
    }

    @Override
    public boolean execute(Host host, ServiceContext context, P10User actor, Spec command, String[] args) {
        if (command.name().equals("listrbl")) {
            for (Rbl rbl : rbls) {
                host.tell(context, actor, rbl.name());
            }
            host.tell(context, actor, "End of list.");
            return true;
        }
        if (args.length < 1) {
            return host.usage(context, actor, command);
        }
        TrustCidr parsed = TrustCidr.parse(args[0]).orElse(null);
        if (parsed == null || parsed.prefixLength() != parsed.network().length * 8) {
            host.tell(context, actor, "Invalid IP address.");
            return false;
        }
        for (Rbl rbl : rbls) {
            rbl.lookup(parsed.address()).ifPresent(reason ->
                    host.tell(context, actor, "RBL: " + rbl.name() + " (" + reason + ")"));
        }
        host.tell(context, actor, "Done.");
        return true;
    }

    @Override
    public void onTimer(Host host, ServiceContext context) {
        long now = Instant.now().getEpochSecond();
        if (now >= nextRefresh) {
            nextRefresh = now + REFRESH_SECONDS;
            rbls.forEach(Rbl::refresh);
        }
    }

    @Override
    public List<String> whoisLines(P10User target) {
        List<String> lines = new ArrayList<>();
        if (target.ipAddress().isEmpty()) {
            return lines;
        }
        for (Rbl rbl : rbls) {
            if (rbl.local()) {
                rbl.lookup(target.ipAddress()).ifPresent(reason ->
                        lines.add("RBL       : " + rbl.name() + " (" + reason + ")"));
            }
        }
        return lines;
    }
}
