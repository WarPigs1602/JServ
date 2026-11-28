package net.midiandmore.jserv;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/** SMTP settings from the optional top-level {@code mailer} block of config.json. */
record MailerConfig(
        String host,
        int port,
        String security,
        String username,
        String password,
        String from,
        int intervalSeconds,
        int maxAttempts) {

    MailerConfig {
        security = security.toLowerCase(Locale.ROOT);
        if (!security.equals("starttls") && !security.equals("ssl") && !security.equals("none")) {
            throw new IllegalArgumentException("mailer.security must be starttls, ssl or none");
        }
        if (host.isBlank() || from.isBlank()) {
            throw new IllegalArgumentException("mailer.host and mailer.from are required");
        }
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1");
        if (security.equals("none") && !loopback) {
            throw new IllegalArgumentException("mailer.security none is only allowed for localhost");
        }
        if (port < 1 || port > 65535 || intervalSeconds < 1 || maxAttempts < 1) {
            throw new IllegalArgumentException("mailer.port, intervalSeconds and maxAttempts are out of range");
        }
    }

    private static void warnIfReadableByOthers(Path path) {
        try {
            var permissions = Files.getPosixFilePermissions(path);
            if (permissions.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ)) {
                System.err.println("[MAILER] WARNING: " + path + " is world-readable but contains secrets; "
                        + "run chmod 600");
            }
        } catch (UnsupportedOperationException | IOException ex) {
            // Non-POSIX file system: nothing to check.
        }
    }

    static Optional<MailerConfig> load(Path path) throws IOException {
        try (Reader reader = Files.newBufferedReader(path);
             JsonReader jsonReader = Json.createReader(reader)) {
            warnIfReadableByOthers(path);
            JsonObject root = jsonReader.readObject();
            JsonObject mailer = root.getJsonObject("mailer");
            if (mailer == null || !mailer.getBoolean("enabled", true)) {
                return Optional.empty();
            }
            return Optional.of(new MailerConfig(
                    mailer.getString("host", ""),
                    mailer.getInt("port", 587),
                    mailer.getString("security", "starttls"),
                    mailer.getString("username", ""),
                    mailer.getString("password", ""),
                    mailer.getString("from", ""),
                    mailer.getInt("intervalSeconds", 30),
                    mailer.getInt("maxAttempts", 5)));
        }
    }
}
