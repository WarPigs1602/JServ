package net.midiandmore.jserv;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Background sender for {@code jserv_mail_outbox}; failed messages are retried up to maxAttempts. */
final class MailerWorker implements Runnable {
    private record Pending(String id, String recipient, String subject, String body) {
    }

    private final Database database;
    private final MailerConfig config;
    private final Session session;
    private volatile boolean running = true;

    MailerWorker(Database database, MailerConfig config) {
        this.database = database;
        this.config = config;
        Properties props = new Properties();
        props.put("mail.smtp.host", config.host());
        props.put("mail.smtp.port", Integer.toString(config.port()));
        props.put("mail.smtp.connectiontimeout", "15000");
        props.put("mail.smtp.timeout", "30000");
        props.put("mail.smtp.writetimeout", "30000");
        props.put("mail.smtp.ssl.checkserveridentity", "true");
        props.put("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
        switch (config.security()) {
            case "ssl" -> props.put("mail.smtp.ssl.enable", "true");
            case "starttls" -> {
                props.put("mail.smtp.starttls.enable", "true");
                props.put("mail.smtp.starttls.required", "true");
            }
            default -> {
            }
        }
        if (config.username().isBlank()) {
            session = Session.getInstance(props);
        } else {
            props.put("mail.smtp.auth", "true");
            session = Session.getInstance(props, new jakarta.mail.Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(config.username(), config.password());
                }
            });
        }
    }

    Thread start() {
        Thread thread = new Thread(this, "jserv-mailer");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    void stop() {
        running = false;
    }

    @Override
    public void run() {
        while (running) {
            try {
                processOnce();
                Thread.sleep(config.intervalSeconds() * 1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException | SQLException ex) {
                System.err.println("[MAILER] Cycle failed: " + ex.getMessage());
                try {
                    Thread.sleep(config.intervalSeconds() * 1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    void processOnce() throws SQLException {
        for (Pending mail : loadPending()) {
            try {
                send(mail);
                markSent(mail.id());
            } catch (MessagingException | RuntimeException ex) {
                markFailed(mail.id(), String.valueOf(ex.getMessage()));
                System.err.println("[MAILER] Could not send " + mail.id() + ": " + ex.getMessage());
            }
        }
    }

    private List<Pending> loadPending() throws SQLException {
        String sql = "SELECT message_id, recipient, subject, body FROM jserv_mail_outbox "
                + "WHERE status = 'pending' ORDER BY created_at LIMIT 50";
        List<Pending> result = new ArrayList<>();
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                result.add(new Pending(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
        }
        return result;
    }

    private void send(Pending mail) throws MessagingException {
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(config.from()));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(mail.recipient(), true));
        message.setSubject(mail.subject().replaceAll("[\\r\\n]+", " "), "UTF-8");
        message.setText(mail.body(), "UTF-8");
        Transport.send(message);
    }

    private void markSent(String id) throws SQLException {
        update("UPDATE jserv_mail_outbox SET status = 'sent', body = '[delivered]', sent_at = ?, attempts = attempts + 1, "
                + "last_error = NULL WHERE message_id = ?", Instant.now().getEpochSecond(), id);
    }

    private void markFailed(String id, String error) {
        String sql = "UPDATE jserv_mail_outbox SET attempts = attempts + 1, last_error = ?, "
                + "status = CASE WHEN attempts + 1 >= ? THEN 'failed' ELSE 'pending' END, "
                + "body = CASE WHEN attempts + 1 >= ? THEN '[discarded]' ELSE body END WHERE message_id = ?";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, error);
            statement.setInt(2, config.maxAttempts());
            statement.setInt(3, config.maxAttempts());
            statement.setString(4, id);
            statement.executeUpdate();
        } catch (SQLException ex) {
            System.err.println("[MAILER] Could not record failure: " + ex.getMessage());
        }
    }

    private void update(String sql, long value, String id) throws SQLException {
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, value);
            statement.setString(2, id);
            statement.executeUpdate();
        }
    }
}
