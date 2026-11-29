package net.midiandmore.jserv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;

/**
 * Probes one host for one kind of open proxy; ported from the newserv proxyscan module. The probe asks the
 * remote proxy to connect back to the ProxyScan listener, which answers with a magic string. If that string
 * arrives through the connection to the scanned host, the host relays connections for anyone.
 */
final class ProxyScanner {
    private static final int READ_SANITY_LIMIT = 10240;
    private static final byte[] ROUTER_MAGIC = "\r\nServer: Mikrotik HttpProxy\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EXT_MAGIC = "DETECTED\n".getBytes(StandardCharsets.US_ASCII);

    enum Type {
        SOCKS4("socks4"), SOCKS5_V4("socks5"), SOCKS5_V6("socks5_v6"), HTTP_V4("http"), HTTP_V6("http_v6"),
        WINGATE("wingate"), CISCO_V4("router"), CISCO_V6("router_v6"), DIRECT("fwdirc"), ROUTER("router"),
        EXT("ext");

        private final String label;

        Type(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }

        boolean needsIpv6() {
            return this == SOCKS5_V6 || this == HTTP_V6 || this == CISCO_V6;
        }
    }

    /** Where the listener can be reached by a proxy; {@code ipv6} is blank when IPv6 scans are disabled. */
    record Config(String ipv4, String ipv6, int listenPort, String magic, String extHost, int extPort,
            int timeoutMillis) {
        byte[] magicBytes() {
            return (magic + "\r\n").getBytes(StandardCharsets.UTF_8);
        }
    }

    /** {@code requested} is false when the host did not even accept the connection. */
    record Result(boolean open, boolean requested) {
    }

    private ProxyScanner() {
    }

    /** Scan names for the configuration: one name may stand for an IPv4 and an IPv6 variant. */
    static Optional<Type[]> typesByName(String name) {
        return Optional.ofNullable(switch (name.toLowerCase(Locale.ROOT)) {
            case "http" -> new Type[] {Type.HTTP_V4, Type.HTTP_V6};
            case "socks5" -> new Type[] {Type.SOCKS5_V4, Type.SOCKS5_V6};
            case "cisco" -> new Type[] {Type.CISCO_V4, Type.CISCO_V6};
            case "socks4" -> new Type[] {Type.SOCKS4};
            case "wingate" -> new Type[] {Type.WINGATE};
            case "direct" -> new Type[] {Type.DIRECT};
            case "router" -> new Type[] {Type.ROUTER};
            case "ext" -> new Type[] {Type.EXT};
            default -> null;
        });
    }

    /** {@code ip} must be a numeric address. */
    static Result probe(Config config, String ip, Type type, int port) {
        InetSocketAddress target;
        try {
            if (type == Type.EXT) {
                if (config.extHost().isBlank() || config.extPort() <= 0) {
                    return new Result(false, false);
                }
                target = new InetSocketAddress(InetAddress.getByName(config.extHost()), config.extPort());
            } else {
                target = new InetSocketAddress(InetAddress.getByName(ip), port);
            }
        } catch (UnknownHostException ex) {
            return new Result(false, false);
        }
        try (Socket socket = new Socket()) {
            socket.connect(target, config.timeoutMillis());
            socket.setSoTimeout(config.timeoutMillis());
            try {
                return new Result(exchange(config, socket, ip, type), true);
            } catch (IOException ex) {
                return new Result(false, true);
            }
        } catch (IOException ex) {
            return new Result(false, false);
        }
    }

    private static boolean exchange(Config config, Socket socket, String ip, Type type) throws IOException {
        OutputStream out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        out.write(request(config, ip, type));
        out.flush();

        byte[] magic = switch (type) {
            case ROUTER -> ROUTER_MAGIC;
            case EXT -> EXT_MAGIC;
            default -> config.magicBytes();
        };
        boolean poke = type != Type.ROUTER && type != Type.EXT;
        long deadline = System.nanoTime() + 2L * config.timeoutMillis() * 1_000_000L;
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        while (received.size() < READ_SANITY_LIMIT && System.nanoTime() < deadline) {
            int count;
            try {
                count = in.read(chunk);
            } catch (SocketTimeoutException ex) {
                return false;
            }
            if (count < 0) {
                return false;
            }
            boolean first = received.size() == 0;
            received.write(chunk, 0, count);
            if (poke && first) {
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
            if (contains(received.toByteArray(), magic)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] request(Config config, String ip, Type type) {
        String v4 = config.ipv4();
        String v6 = config.ipv6();
        int port = config.listenPort();
        String text = switch (type) {
            case HTTP_V4 -> "CONNECT " + v4 + ":" + port + " HTTP/1.0\r\n\r\n\r\n";
            case HTTP_V6 -> "CONNECT [" + v6 + "]:" + port + " HTTP/1.0\r\n\r\n\r\n";
            case WINGATE -> v4 + ":" + port + "\r\n";
            case CISCO_V4 -> "cisco\r\ntelnet " + v4 + " " + port + "\r\n";
            case CISCO_V6 -> "cisco\r\ntelnet " + v6 + " " + port + "\r\n";
            case DIRECT -> "PRIVMSG\r\n";
            case ROUTER -> "GET /nonexistent HTTP/1.0\r\n\r\n";
            case EXT -> "SCAN " + ip + "\n";
            default -> null;
        };
        if (text != null) {
            return text.getBytes(StandardCharsets.US_ASCII);
        }
        return socksRequest(config, type);
    }

    private static byte[] socksRequest(Config config, Type type) {
        int port = config.listenPort();
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        try {
            if (type == Type.SOCKS4) {
                request.write(new byte[] {4, 1, (byte) (port >> 8), (byte) port});
                request.write(InetAddress.getByName(config.ipv4()).getAddress());
                request.write(0);
            } else {
                // Method negotiation followed directly by the connect request, as the original does.
                request.write(new byte[] {5, 1, 0});
                boolean v6 = type == Type.SOCKS5_V6;
                request.write(new byte[] {5, 1, 0, (byte) (v6 ? 4 : 1)});
                request.write(InetAddress.getByName(v6 ? config.ipv6() : config.ipv4()).getAddress());
                request.write(new byte[] {(byte) (port >> 8), (byte) port});
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Invalid ProxyScan listener address", ex);
        }
        return request.toByteArray();
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int start = 0; start + needle.length <= haystack.length; start++) {
            for (int index = 0; index < needle.length; index++) {
                if (haystack[start + index] != needle[index]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
