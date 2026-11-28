package net.midiandmore.jserv;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class SaslService implements P10Service {
    private static final int SASL_CHUNK_SIZE = 400;
    private static final String SASL_MECHANISMS = "PLAIN SCRAM-SHA-1 SCRAM-SHA-256 SCRAM-SHA-512";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ChanServStore store;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor authenticationWorkers;

    SaslService(ChanServStore store) {
        this.store = store;
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "jserv-sasl");
            thread.setDaemon(true);
            return thread;
        };
        authenticationWorkers = new ThreadPoolExecutor(
                1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(128), factory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void onMessage(ServiceContext context, String sourceNumeric, String sourceNick, String message) {
    }

    @Override
    public void onNetworkEvent(ServiceContext context, P10Event event) {
        if (!(event instanceof P10Event.UnhandledCommand command)) {
            return;
        }
        if ("AUTHENTICATE".equals(command.command())) {
            handleAuthenticate(context, command.parameters());
        } else if ("AUTHENTICATE".equalsIgnoreCase(command.prefix())) {
            List<String> parameters = new ArrayList<>();
            parameters.add(command.command());
            parameters.addAll(command.parameters());
            handleAuthenticate(context, parameters);
        }
    }

    private void handleAuthenticate(ServiceContext context, List<String> parameters) {
        if (parameters.size() < 2) {
            return;
        }
        String targetNick = parameters.get(0);
        String host;
        String payload;
        if (parameters.size() >= 3) {
            host = parameters.get(1);
            payload = String.join(" ", parameters.subList(2, parameters.size()));
        } else {
            host = targetNick;
            payload = parameters.get(1);
        }
        if (payload.startsWith(":")) {
            payload = payload.substring(1);
        }
        String target = targetNick;
        String saslHost = host.isBlank() ? targetNick : host;
        String saslPayload = payload;
        try {
            authenticationWorkers.execute(() -> processAuthenticate(context, target, saslHost, saslPayload));
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            sessions.remove(targetNick);
            sendAuthenticate(context, targetNick, saslHost, "F");
        }
    }

    private void processAuthenticate(ServiceContext context, String targetNick, String host, String payload) {
        if ("*".equals(payload)) {
            sessions.remove(targetNick);
            return;
        }
        Session session = sessions.computeIfAbsent(targetNick, ignored -> new Session());
        session.host = host;
        if ("+".equals(payload)) {
            if (session.received.length() == 0) {
                return;
            }
            payload = session.received.toString();
            session.received.setLength(0);
            processCompletePayload(context, targetNick, session, payload);
            return;
        }
        if (session.mechanism == null) {
            processCompletePayload(context, targetNick, session, payload);
            return;
        }
        if (payload.equalsIgnoreCase(session.mechanism) && session.serverFirst == null
                && session.received.length() == 0) {
            return;
        }
        if (payload.length() == SASL_CHUNK_SIZE) {
            session.received.append(payload);
            return;
        }
        if (session.received.length() > 0) {
            session.received.append(payload);
            payload = session.received.toString();
            session.received.setLength(0);
        }
        processCompletePayload(context, targetNick, session, payload);
    }

    private void processCompletePayload(ServiceContext context, String targetNick, Session session, String payload) {
        if (payload.isEmpty()) {
            return;
        }
        try {
            if (session.mechanism == null) {
                start(context, targetNick, session, payload);
            } else if ("PLAIN".equals(session.mechanism)) {
                finishPlain(context, targetNick, session, payload);
            } else {
                finishScram(context, targetNick, session, payload);
            }
        } catch (Exception ex) {
            sessions.remove(targetNick, session);
            sendAuthenticate(context, targetNick, session.host, "*");
        }
    }

    private void start(ServiceContext context, String targetNick, Session session, String mechanism) {
        String normalized = mechanism.toUpperCase(Locale.ROOT);
        if (!normalized.equals("PLAIN") && !normalized.equals("SCRAM-SHA-1")
                && !normalized.equals("SCRAM-SHA-256") && !normalized.equals("SCRAM-SHA-512")) {
            sendAuthenticateMechanisms(context, targetNick, session.host);
            return;
        }
        session.mechanism = normalized;
        sendAuthenticate(context, targetNick, session.host, "+");
    }

    private void finishPlain(ServiceContext context, String targetNick, Session session, String payload) {
        String[] values = new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8).split("\u0000", -1);
        if (values.length != 3 || values[1].isBlank() || values[2].isEmpty()) {
            throw new IllegalArgumentException("Invalid PLAIN credentials");
        }
        String username = values[1];
        boolean authorized = values[0].isBlank() || values[0].equalsIgnoreCase(username);
        AuthResult result = authorized && store.authenticate(username, values[2]) ? accountResult(username) : null;
        if (result != null) {
            sendAuthSuccess(context, targetNick, session.host, result);
        } else {
            sendAuthenticate(context, targetNick, session.host, "F");
        }
        sessions.remove(targetNick, session);
    }

    private AuthResult accountResult(String username) {
        String account = store.accountName(username).orElse(null);
        return account == null ? null
                : new AuthResult(account, System.currentTimeMillis() / 1000, store.accountId(account));
    }

    private void finishScram(ServiceContext context, String targetNick, Session session, String payload)
            throws GeneralSecurityException {
        String message = new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8);
        if (session.serverFirst == null) {
            if (!message.startsWith("n,,")) {
                throw new IllegalArgumentException("Invalid SCRAM client-first GS2 header");
            }
            Map<String, String> attributes = attributes(message.substring(3));
            session.username = Scram.unescape(required(attributes, "n"));
            session.hash = session.mechanism.endsWith("512") ? "SHA-512"
                    : session.mechanism.endsWith("256") ? "SHA-256" : "SHA-1";
            session.credentials = store.scramCredentials(session.username, session.hash)
                    .orElseThrow(() -> new IllegalArgumentException("No SCRAM credentials found"));
            String nonce = required(attributes, "r");
            session.nonce = nonce + Scram.base64(randomBytes(18));
            session.clientFirstBare = message.substring(3);
            session.serverFirst = "r=" + session.nonce + ",s=" + Scram.base64(session.credentials.salt())
                    + ",i=" + session.credentials.iterations();
            sendAuthenticate(context, targetNick, session.host,
                    Scram.base64(session.serverFirst.getBytes(StandardCharsets.UTF_8)));
            return;
        }
        Map<String, String> attributes = attributes(message);
        String proof = required(attributes, "p");
        if (!session.nonce.equals(required(attributes, "r")) || !"biws".equals(required(attributes, "c"))) {
            throw new IllegalArgumentException("Invalid SCRAM final message");
        }
        String withoutProof = message.substring(0, message.lastIndexOf(",p="));
        String authMessage = session.clientFirstBare + "," + session.serverFirst + "," + withoutProof;
        byte[] salted = session.credentials.saltedPassword();
        byte[] clientKey = Scram.hmac(session.hash, salted, "Client Key");
        byte[] storedKey = MessageDigest.getInstance(session.hash).digest(clientKey);
        byte[] signature = Scram.hmac(session.hash, storedKey, authMessage);
        if (!Scram.equals(Scram.xor(Base64.getDecoder().decode(proof), signature), clientKey)) {
            throw new IllegalArgumentException("Invalid SCRAM proof");
        }
        byte[] serverKey = Scram.hmac(session.hash, salted, "Server Key");
        AuthResult result = accountResult(session.username);
        if (result != null) {
            String verifier = "v=" + Scram.base64(Scram.hmac(session.hash, serverKey, authMessage));
            sendAuthenticate(context, targetNick, session.host,
                    Scram.base64(verifier.getBytes(StandardCharsets.UTF_8)));
            sendAuthSuccess(context, targetNick, session.host, result);
        } else {
            sendAuthenticate(context, targetNick, session.host, "F");
        }
        sessions.remove(targetNick, session);
    }

    private void sendAuthenticate(ServiceContext context, String targetNick, String host, String payload) {
        if (payload.length() <= SASL_CHUNK_SIZE) {
            context.sendRaw("%s AUTHENTICATE %s %s %s".formatted(
                    context.serverNumeric(), targetNick, host, payload));
            return;
        }
        for (int offset = 0; offset < payload.length(); offset += SASL_CHUNK_SIZE) {
            context.sendRaw("%s AUTHENTICATE %s %s %s".formatted(
                    context.serverNumeric(), targetNick, host,
                    payload.substring(offset, Math.min(offset + SASL_CHUNK_SIZE, payload.length()))));
        }
        if (payload.length() % SASL_CHUNK_SIZE == 0) {
            context.sendRaw("%s AUTHENTICATE %s %s +".formatted(
                    context.serverNumeric(), targetNick, host));
        }
    }

    private void sendAuthenticateMechanisms(ServiceContext context, String targetNick, String host) {
        context.sendRaw("%s AUTHENTICATE %s %s M :%s".formatted(
                context.serverNumeric(), targetNick, host, SASL_MECHANISMS));
    }

    private void sendAuthSuccess(ServiceContext context, String targetNick, String host, AuthResult result) {
        context.sendRaw("%s AUTHENTICATE %s %s S %s %d %d".formatted(
                context.serverNumeric(), targetNick, host, result.account(), result.timestamp(), result.id()));
    }

    private static Map<String, String> attributes(String message) {
        Map<String, String> result = new HashMap<>();
        for (String item : message.split(",")) {
            int separator = item.indexOf('=');
            if (separator <= 0 || result.put(item.substring(0, separator), item.substring(separator + 1)) != null) {
                throw new IllegalArgumentException("Invalid SCRAM attributes");
            }
        }
        return result;
    }

    private static String required(Map<String, String> values, String name) {
        String value = values.get(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Missing SCRAM attribute " + name);
        }
        return value;
    }

    private static byte[] randomBytes(int length) {
        byte[] result = new byte[length];
        RANDOM.nextBytes(result);
        return result;
    }

    private record AuthResult(String account, long timestamp, long id) {
    }

    private static final class Session {
        private String mechanism;
        private String username;
        private ChanServStore.ScramCredentials credentials;
        private String hash;
        private String nonce;
        private String clientFirstBare;
        private String serverFirst;
        private String host;
        private final StringBuilder received = new StringBuilder();
    }
}
