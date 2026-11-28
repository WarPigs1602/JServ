package net.midiandmore.jserv;

import jakarta.json.JsonObject;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.extensions.DefaultExtension;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.DefaultSSLWebSocketServerFactory;
import org.java_websocket.server.WebSocketServer;

/**
 * Bidirectional API channel: network events are pushed to clients and instructions are received on the same
 * encrypted connection. Authentication happens during the HTTP upgrade handshake.
 */
final class ApiWebSocket extends WebSocketServer {
    static final int MAX_CLIENTS = 8;
    private static final Logger LOG = Logger.getLogger(ApiWebSocket.class.getName());
    private static final int MAX_FRAME_BYTES = 64 * 1024;

    private final Predicate<ClientHandshake> authenticator;
    private final Function<JsonObject, ApiServer.Outcome> dispatcher;
    private final java.util.concurrent.Executor executor;
    private final CountDownLatch started = new CountDownLatch(1);
    private volatile Exception startFailure;

    ApiWebSocket(InetSocketAddress address, SSLContext sslContext, Predicate<ClientHandshake> authenticator,
            Function<JsonObject, ApiServer.Outcome> dispatcher, java.util.concurrent.Executor executor) {
        super(address, List.of(new Draft_6455(List.of(new DefaultExtension()), MAX_FRAME_BYTES)));
        this.authenticator = authenticator;
        this.dispatcher = dispatcher;
        this.executor = executor;
        setReuseAddr(true);
        setConnectionLostTimeout(30);
        if (sslContext != null) {
            setWebSocketFactory(new DefaultSSLWebSocketServerFactory(sslContext));
        }
    }

    void startAndAwait() {
        start();
        try {
            if (!started.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The API WebSocket listener did not start in time");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while starting the API WebSocket listener", ex);
        }
        if (startFailure != null) {
            throw new IllegalStateException("Unable to start the API WebSocket listener", startFailure);
        }
    }

    void publish(JsonObject event) {
        if (!getConnections().isEmpty()) {
            broadcast(event.toString());
        }
    }

    void shutdown() {
        try {
            stop(1000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(WebSocket conn,
            org.java_websocket.drafts.Draft draft, ClientHandshake request) throws InvalidDataException {
        ServerHandshakeBuilder builder = super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
        if (!authenticator.test(request)) {
            LOG.warning("API WebSocket handshake rejected: missing or wrong token/password");
            throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "unauthorized");
        }
        if (getConnections().size() >= MAX_CLIENTS) {
            LOG.warning("API WebSocket handshake rejected: too many clients");
            throw new InvalidDataException(CloseFrame.TRY_AGAIN_LATER, "too_many_streams");
        }
        return builder;
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        conn.send("{\"type\":\"hello\"}");
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        executor.execute(() -> {
            ApiServer.Outcome outcome = dispatcher.apply(ApiServer.parseObject(message));
            if (conn.isOpen()) {
                conn.send(outcome.envelope().toString());
            }
        });
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        LOG.log(Level.FINE, "API WebSocket client disconnected ({0})", code);
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        if (conn == null) {
            startFailure = ex;
            started.countDown();
        } else {
            LOG.log(Level.FINE, "API WebSocket error", ex);
        }
    }

    @Override
    public void onStart() {
        started.countDown();
    }
}
