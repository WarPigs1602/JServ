package net.midiandmore.jserv;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Optional;

record TrustCidr(byte[] network, int prefixLength) {
    private static final String P10_BASE64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789[]";

    TrustCidr {
        network = network.clone();
        if (network.length != 4 && network.length != 16) {
            throw new IllegalArgumentException("An IP address must contain 4 or 16 bytes");
        }
        int maxPrefix = network.length * 8;
        if (prefixLength < 0 || prefixLength > maxPrefix || !isNormalized(network, prefixLength)) {
            throw new IllegalArgumentException("CIDR network must be normalized");
        }
    }

    @Override
    public byte[] network() {
        return network.clone();
    }

    static Optional<TrustCidr> parse(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String[] parts = value.split("/", -1);
        if (parts.length > 2 || parts[0].isBlank()) {
            return Optional.empty();
        }
        try {
            boolean ipv6Syntax = parts[0].contains(":");
            byte[] address = parseAddress(parts[0]);
            int rawPrefix = parts.length == 1
                    ? ipv6Syntax ? 128 : address.length * 8
                    : Integer.parseInt(parts[1]);
            int maxPrefix = ipv6Syntax ? 128 : address.length * 8;
            if (rawPrefix < 0 || rawPrefix > maxPrefix) {
                return Optional.empty();
            }
            int prefix = ipv6Syntax && address.length == 4 ? rawPrefix - 96 : rawPrefix;
            return Optional.of(new TrustCidr(address, prefix));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    static Optional<String> canonicalAddress(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String[] parts = value.split("/", -1);
        if (parts.length > 2 || parts[0].isBlank()) {
            return Optional.empty();
        }
        try {
            byte[] address = parseAddress(parts[0]);
            if (parts.length == 2) {
                int maxPrefix = parts[0].contains(":") ? 128 : address.length * 8;
                int prefix = Integer.parseInt(parts[1]);
                if (prefix < 0 || prefix > maxPrefix) {
                    return Optional.empty();
                }
            }
            return Optional.of(InetAddress.getByAddress(address).getHostAddress());
        } catch (IllegalArgumentException | UnknownHostException ex) {
            return Optional.empty();
        }
    }

    static Optional<String> decodeP10(String encoded) {
        if (encoded == null) {
            return Optional.empty();
        }
        try {
            byte[] address;
            if (encoded.length() == 6) {
                long value = decodeBase64(encoded) & 0xffff_ffffL;
                if (value == 0) {
                    address = new byte[16];
                } else {
                    address = new byte[] {
                            (byte) (value >>> 24), (byte) (value >>> 16),
                            (byte) (value >>> 8), (byte) value
                    };
                }
            } else {
                address = decodeIpv6(encoded);
            }
            return Optional.of(InetAddress.getByAddress(address).getHostAddress());
        } catch (IllegalArgumentException | UnknownHostException ex) {
            return Optional.empty();
        }
    }

    /** Encodes a dotted IPv4 address as the six-character P10 base64 form; unusable input encodes as 0.0.0.0. */
    static String encodeP10Ipv4(String address) {
        long value = 0;
        String[] octets = address == null ? new String[0] : address.split("\\.", -1);
        if (octets.length == 4) {
            try {
                for (String octet : octets) {
                    int part = Integer.parseInt(octet);
                    if (part < 0 || part > 255) {
                        return "AAAAAA";
                    }
                    value = (value << 8) | part;
                }
            } catch (NumberFormatException ex) {
                return "AAAAAA";
            }
        }
        char[] encoded = new char[6];
        for (int index = encoded.length - 1; index >= 0; index--) {
            encoded[index] = P10_BASE64.charAt((int) (value & 63));
            value >>>= 6;
        }
        return new String(encoded);
    }

    boolean contains(String address) {
        try {
            byte[] candidate = parseAddress(address);
            if (candidate.length != network.length) {
                return false;
            }
            for (int bit = 0; bit < prefixLength; bit++) {
                if (bit(network, bit) != bit(candidate, bit)) {
                    return false;
                }
            }
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    static boolean sameSubnet(String first, String second, int prefixLength) {
        try {
            byte[] a = parseAddress(first);
            byte[] b = parseAddress(second);
            if (a.length != b.length || prefixLength < 0 || prefixLength > a.length * 8) {
                return false;
            }
            for (int bit = 0; bit < prefixLength; bit++) {
                if (bit(a, bit) != bit(b, bit)) {
                    return false;
                }
            }
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    String display() {
        try {
            String address = InetAddress.getByAddress(network).getHostAddress();
            return address + "/" + prefixLength;
        } catch (UnknownHostException ex) {
            throw new IllegalStateException("Invalid stored CIDR", ex);
        }
    }

    String address() {
        try {
            return InetAddress.getByAddress(network).getHostAddress();
        } catch (UnknownHostException ex) {
            throw new IllegalStateException("Invalid stored IP address", ex);
        }
    }

    private static byte[] parseAddress(String value) {
        if (!value.matches("[0-9a-fA-F:.]+")) {
            throw new IllegalArgumentException("IP address must be numeric");
        }
        try {
            byte[] address = InetAddress.getByName(value).getAddress();
            if (address.length == 16 && isIpv4Mapped(address)) {
                return Arrays.copyOfRange(address, 12, 16);
            }
            return address;
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("Invalid IP address", ex);
        }
    }

    private static byte[] decodeIpv6(String encoded) {
        byte[] address = new byte[16];
        int segment = 0;
        int position = 0;
        while (position < encoded.length()) {
            if (encoded.charAt(position) == '_') {
                if (segment == 8) {
                    throw new IllegalArgumentException("Invalid P10 IPv6 address");
                }
                int remainingSegments = (encoded.length() - position - 1) / 3;
                int zeroSegments = 7 - segment - remainingSegments + 1;
                if (zeroSegments < 1) {
                    throw new IllegalArgumentException("Invalid P10 IPv6 compression");
                }
                segment += zeroSegments;
                position++;
                continue;
            }
            if (position + 3 > encoded.length() || segment >= 8) {
                throw new IllegalArgumentException("Invalid P10 IPv6 address");
            }
            int value = (int) decodeBase64(encoded.substring(position, position + 3));
            if (value > 0xffff) {
                throw new IllegalArgumentException("Invalid P10 IPv6 segment");
            }
            address[segment * 2] = (byte) (value >>> 8);
            address[segment * 2 + 1] = (byte) value;
            segment++;
            position += 3;
        }
        if (segment != 8) {
            throw new IllegalArgumentException("Incomplete P10 IPv6 address");
        }
        return address;
    }

    private static long decodeBase64(String value) {
        long result = 0;
        for (char character : value.toCharArray()) {
            int digit = P10_BASE64.indexOf(character);
            if (digit < 0) {
                throw new IllegalArgumentException("Invalid P10 base64 digit");
            }
            result = (result << 6) | digit;
        }
        return result;
    }

    private static boolean isNormalized(byte[] address, int prefixLength) {
        for (int bit = prefixLength; bit < address.length * 8; bit++) {
            if (bit(address, bit) != 0) {
                return false;
            }
        }
        return true;
    }

    private static int bit(byte[] address, int index) {
        return (address[index / 8] >>> (7 - index % 8)) & 1;
    }

    private static boolean isIpv4Mapped(byte[] address) {
        for (int index = 0; index < 10; index++) {
            if (address[index] != 0) {
                return false;
            }
        }
        return address[10] == (byte) 0xff && address[11] == (byte) 0xff;
    }
}
