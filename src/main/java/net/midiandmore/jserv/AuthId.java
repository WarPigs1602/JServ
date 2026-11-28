package net.midiandmore.jserv;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Registration auth-ids: 256-bit random bearer tokens from a CSPRNG. Only the SHA-256 digest is stored, so a
 * leaked database does not reveal usable links. The input is high-entropy, hence no salt or slow hash is needed.
 */
final class AuthId {
    static final int TOKEN_BYTES = 32;
    static final long DEFAULT_TTL_SECONDS = 3600L;
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private AuthId() {
    }

    static String generate() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static boolean wellFormed(String authId) {
        return authId != null && FORMAT.matcher(authId).matches();
    }

    static String hash(String authId) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(authId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    /** Accepts https URLs, or http only for loopback hosts (development). */
    static String validateBaseUrl(String url) {
        URI uri = URI.create(url.trim());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
        if (host.isEmpty() || !(scheme.equals("https") || (scheme.equals("http") && loopback))
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("authUrl must be an https URL (http only for localhost)");
        }
        return uri.toString();
    }

    /** Keyed proof binding the token to the account id; recomputed and compared by auth.php. */
    static String proof(String secret, long accountId, String authId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(
                    mac.doFinal((accountId + ":" + authId).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 is not available", ex);
        }
    }

    static String link(String baseUrl, String authId, String proof) {
        return baseUrl + (baseUrl.contains("?") ? "&" : "?") + "auth=" + authId + "&h=" + proof;
    }
}
