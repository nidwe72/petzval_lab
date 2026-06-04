package at.sciens.petzval;

import com.fasterxml.jackson.databind.ObjectMapper;
import graphql.ExecutionInput;
import graphql.ExecutionResult;
import graphql.GraphQL;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 11.N — render-progress over WebSocket.
 *
 * <p>Speaks the {@code graphql-transport-ws} message shape ({@code
 * connection_init}/{@code connection_ack} → {@code subscribe} → {@code next}*
 * → {@code complete}) over a plain Javalin WebSocket. We control both ends
 * (the Dart client hand-rolls the same messages over {@code web_socket_channel},
 * §4.2), so there is no {@code Sec-WebSocket-Protocol} subprotocol negotiation
 * to coordinate with Jetty — just the JSON message exchange.
 *
 * <p>Each {@code subscribe} runs the GraphQL subscription; graphql-java returns
 * an {@link ExecutionResult} whose {@code getData()} is a {@link Publisher} of
 * per-event {@code ExecutionResult}s, which we relay as {@code next} frames.
 */
final class GraphQLWsHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GraphQLWsHandler.class);

    private final GraphQL graphQL;
    private final ObjectMapper json;

    /** Per-connection state, keyed by Javalin session id. */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    GraphQLWsHandler(GraphQL graphQL, ObjectMapper json) {
        this.graphQL = graphQL;
        this.json = json;
    }

    /** One WebSocket connection: a send-serialising lock + its live ops. */
    private static final class Session {
        final Object sendLock = new Object();
        final Map<String, Subscription> ops = new ConcurrentHashMap<>();
    }

    void configure(WsConfig ws) {
        ws.onConnect(ctx -> sessions.put(ctx.sessionId(), new Session()));
        ws.onClose(ctx -> closeSession(ctx.sessionId()));
        ws.onError(ctx -> closeSession(ctx.sessionId()));
        ws.onMessage(ctx -> {
            try {
                onMessage(ctx);
            } catch (Exception e) {
                LOG.debug("ws message handling failed: {}", e.toString());
            }
        });
    }

    @SuppressWarnings("unchecked")
    private void onMessage(WsMessageContext ctx) throws Exception {
        Session session = sessions.computeIfAbsent(ctx.sessionId(), k -> new Session());
        Map<String, Object> m = json.readValue(ctx.message(), Map.class);
        String type = String.valueOf(m.get("type"));
        switch (type) {
            case "connection_init" -> send(ctx, session, Map.of("type", "connection_ack"));
            case "ping" -> send(ctx, session, Map.of("type", "pong"));
            case "pong" -> { /* no-op */ }
            case "subscribe" -> subscribe(ctx, session, m);
            case "complete" -> {
                Subscription s = session.ops.remove(String.valueOf(m.get("id")));
                if (s != null) s.cancel();
            }
            default -> LOG.debug("ws: ignoring message type {}", type);
        }
    }

    @SuppressWarnings("unchecked")
    private void subscribe(WsContext ctx, Session session, Map<String, Object> m) {
        String opId = String.valueOf(m.get("id"));
        Map<String, Object> payload = m.get("payload") instanceof Map
                ? (Map<String, Object>) m.get("payload") : Map.of();
        String query = (String) payload.get("query");
        Map<String, Object> variables = payload.get("variables") instanceof Map
                ? (Map<String, Object>) payload.get("variables") : Map.of();

        ExecutionInput input = ExecutionInput.newExecutionInput(query)
                .variables(variables)
                .build();
        ExecutionResult exec = graphQL.execute(input);
        Object data = exec.getData();
        LOG.info("ws subscribe op={} dataIsPublisher={} errors={}",
                opId, data instanceof Publisher, exec.getErrors());
        if (!(data instanceof Publisher)) {
            // Validation error, or a non-subscription operation slipped in.
            send(ctx, session, Map.of("id", opId, "type", "error",
                    "payload", errorPayload(exec)));
            return;
        }

        Publisher<ExecutionResult> stream = (Publisher<ExecutionResult>) data;
        stream.subscribe(new Subscriber<>() {
            @Override public void onSubscribe(Subscription s) {
                session.ops.put(opId, s);
                s.request(Long.MAX_VALUE);
            }
            @Override public void onNext(ExecutionResult er) {
                send(ctx, session, Map.of("id", opId, "type", "next",
                        "payload", er.toSpecification()));
            }
            @Override public void onError(Throwable t) {
                LOG.warn("ws subscription op={} error: {}", opId, t.toString());
                send(ctx, session, Map.of("id", opId, "type", "error",
                        "payload", List.of(Map.of("message",
                                String.valueOf(t.getMessage())))));
                session.ops.remove(opId);
            }
            @Override public void onComplete() {
                LOG.info("ws subscription op={} complete", opId);
                send(ctx, session, Map.of("id", opId, "type", "complete"));
                session.ops.remove(opId);
            }
        });
    }

    private static List<Object> errorPayload(ExecutionResult exec) {
        if (exec.getErrors() == null || exec.getErrors().isEmpty()) {
            return List.of(Map.of("message", "subscription did not produce a stream"));
        }
        return exec.getErrors().stream().map(e -> (Object) e.toSpecification()).toList();
    }

    private void closeSession(String sessionId) {
        Session session = sessions.remove(sessionId);
        if (session == null) return;
        for (Subscription s : session.ops.values()) {
            try { s.cancel(); } catch (RuntimeException ignored) { /* shutting down */ }
        }
        session.ops.clear();
    }

    /** Serialise sends per connection — onNext runs on the publisher's thread,
     *  which can race connection_ack/pong sent on the Javalin message thread. */
    private void send(WsContext ctx, Session session, Map<String, Object> msg) {
        try {
            String s = json.writeValueAsString(msg);
            synchronized (session.sendLock) {
                ctx.send(s);
            }
        } catch (Exception e) {
            LOG.debug("ws send failed: {}", e.toString());
        }
    }
}
