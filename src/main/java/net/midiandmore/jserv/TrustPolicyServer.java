package net.midiandmore.jserv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class TrustPolicyServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(TrustPolicyServer.class.getName());
    private static final int NONCE_BYTES = 16;
    private static final int MAX_LINE_BYTES = 8192;
    private static final int AUTH_TIMEOUT_SECONDS = 30;

    enum Failure {
        NONE,
        NODE_COUNT,
        GROUP_COUNT,
        IDENT_REQUIRED,
        IDENT_COUNT,
        OTHER
    }

    record CheckResult(boolean allowed, String message, boolean unthrottle, Failure failure) {
        CheckResult(boolean allowed, String message, boolean unthrottle) {
            this(allowed, message, unthrottle, allowed ? Failure.NONE : Failure.OTHER);
        }

        CheckResult {
            message = message == null ? "" : message;
            failure = failure == null ? Failure.OTHER : failure;
        }
    }

    @FunctionalInterface
    interface CheckHandler {
        CheckResult check(String username, String address);
    }

    private final Map<String, String> credentials;
    private final CheckHandler checkHandler;
    private final SecureRandom random = new SecureRandom();
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final Map<String, Client> authenticatedServers = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            1, 16, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(48), task -> {
                Thread thread = new Thread(task, "jserv-trust-policy-client");
                thread.setDaemon(true);
                return thread;
            });
    private final ServerSocket listener;
    private final Thread acceptor;

    TrustPolicyServer(InetSocketAddress address, Map<String, String> credentials, CheckHandler checkHandler) {
        this.credentials = Map.copyOf(credentials);
        this.checkHandler = checkHandler;
        try {
            listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(address, 64);
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to bind Trusts policy listener at " + address, ex);
        }
        acceptor = new Thread(this::acceptConnections, "jserv-trust-policy-listener");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int localPort() {
        return listener.getLocalPort();
    }

    List<String> authenticatedServers() {
        return authenticatedServers.keySet().stream().sorted().toList();
    }

    List<String> statuses() {
        return clients.stream().map(Client::status).sorted().toList();
    }

    @Override
    public void close() {
        try {
            listener.close();
        } catch (IOException ex) {
            LOG.log(Level.FINE, "Trusts policy listener was already closed", ex);
        }
        clients.forEach(Client::close);
        workers.shutdownNow();
        try {
            if (!workers.awaitTermination(2, TimeUnit.SECONDS)) {
                LOG.warning("Trusts policy clients did not stop within two seconds");
            }
            acceptor.join(2000);
            if (acceptor.isAlive()) {
                LOG.warning("Trusts policy listener did not stop within two seconds");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void acceptConnections() {
        while (!listener.isClosed()) {
            try {
                Socket socket = listener.accept();
                socket.setTcpNoDelay(true);
                Client client = new Client(socket);
                clients.add(client);
                try {
                    workers.execute(client);
                } catch (java.util.concurrent.RejectedExecutionException ex) {
                    clients.remove(client);
                    client.close();
                    LOG.warning("Rejected Trusts policy client because the worker queue is full");
                }
            } catch (IOException ex) {
                if (!listener.isClosed()) {
                    LOG.log(Level.SEVERE, "Trusts policy listener failed to accept a client", ex);
                }
            }
        }
    }

    private final class Client implements Runnable {
        private final Socket socket;
        private final OutputStream output;
        private final long connectedAt = System.currentTimeMillis() / 1000;
        private final AtomicInteger accepted = new AtomicInteger();
        private final AtomicInteger rejected = new AtomicInteger();
        private final AtomicInteger unthrottled = new AtomicInteger();
        private volatile String authenticatedServer;
        private boolean closed;

        private Client(Socket socket) throws IOException {
            this.socket = socket;
            this.output = socket.getOutputStream();
        }

        @Override
        public void run() {
            try (socket; InputStream input = socket.getInputStream()) {
                socket.setSoTimeout(AUTH_TIMEOUT_SECONDS * 1000);
                byte[] nonce = new byte[NONCE_BYTES];
                random.nextBytes(nonce);
                String nonceHex = HexFormat.of().formatHex(nonce);
                writeLine("AUTH " + nonceHex);
                String line;
                while ((line = readLine(input)) != null) {
                    if (!handleLine(line, nonceHex)) {
                        break;
                    }
                }
            } catch (IOException ex) {
                if (!socket.isClosed()) {
                    LOG.log(Level.FINE, "Trusts policy client disconnected", ex);
                }
            } finally {
                close();
                clients.remove(this);
            }
        }

        private boolean handleLine(String line, String nonceHex) throws IOException {
            String[] tokens = line.split(" ", -1);
            if (authenticatedServer == null && "AUTH".equals(tokens[0])) {
                if (tokens.length != 3 || tokens[1].isBlank() || tokens[2].isBlank()) {
                    writeLine("QUIT incorrect arg count for command.");
                    return false;
                }
                String secret = credentials.get(tokens[1]);
                if (secret == null) {
                    writeLine("QUIT Invalid servername.");
                    return false;
                }
                if (!matchesMac(secret, nonceHex, tokens[2])) {
                    writeLine("QUIT Bad MAC.");
                    return false;
                }
                authenticatedServer = tokens[1];
                Client previous = authenticatedServers.put(authenticatedServer, this);
                if (previous != null && previous != this) {
                    previous.writeLine("QUIT New connection with same server name.");
                    previous.close();
                }
                socket.setSoTimeout(0);
                writeLine("AUTHOK");
                return true;
            }
            if ("VERSION".equals(tokens[0])) {
                return true;
            }
            if (authenticatedServer == null || !"CHECK".equals(tokens[0])) {
                writeLine("QUIT Bad command.");
                return false;
            }
            if (tokens.length != 4 || tokens[1].isBlank() || tokens[2].isBlank() || tokens[3].isBlank()) {
                writeLine("QUIT incorrect arg count for command.");
                return false;
            }
            CheckResult result = checkHandler.check(tokens[2], tokens[3]);
            if (!result.allowed()) {
                rejected.incrementAndGet();
                writeLine("KILL " + tokens[1] + " " + safeLine(result.message()));
                return true;
            }
            if (result.unthrottle()) {
                unthrottled.incrementAndGet();
                writeLine("UNTHROTTLE " + tokens[1]);
            }
            accepted.incrementAndGet();
            writeLine("PASS " + tokens[1]
                    + (result.message().isBlank() ? "" : " " + safeLine(result.message())));
            return true;
        }

        private String status() {
            long connectedFor = Math.max(0, System.currentTimeMillis() / 1000 - connectedAt);
            return String.format("%-35s %-20s %-15d %-15d %-15d",
                    authenticatedServer == null ? "<unauthenticated connection>" : authenticatedServer,
                    connectedFor + "s", accepted.get(), rejected.get(), unthrottled.get());
        }

        private synchronized void writeLine(String line) throws IOException {
            if (closed) {
                return;
            }
            output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        private synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (authenticatedServer != null) {
                authenticatedServers.remove(authenticatedServer, this);
            }
            try {
                socket.close();
            } catch (IOException ex) {
                LOG.log(Level.FINE, "Unable to close Trusts policy client socket", ex);
            }
        }
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int next = input.read();
            if (next < 0) {
                return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
            }
            if (next == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, length, StandardCharsets.UTF_8);
            }
            if (next == 0 || next == '\r') {
                throw new IOException("Invalid control character in Trusts policy line");
            }
            if (line.size() >= MAX_LINE_BYTES) {
                throw new IOException("Trusts policy line exceeds the maximum length");
            }
            line.write(next);
        }
    }

    private static boolean matchesMac(String secret, String nonceHex, String supplied) {
        try {
            Mac mac = Mac.getInstance("HmacMD5");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacMD5"));
            String expected = HexFormat.of().formatHex(mac.doFinal(nonceHex.getBytes(StandardCharsets.US_ASCII)));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                    supplied.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-MD5 is unavailable for Newserv TRUST compatibility", ex);
        }
    }

    private static String safeLine(String value) {
        return value.replaceAll("[\\p{Cntrl}]", " ");
    }
}
