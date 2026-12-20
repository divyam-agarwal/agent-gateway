package dev.agentgateway.testsupport;

import dev.agentgateway.downstream.DownstreamTransport;
import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.IntNode;

/**
 * In-memory {@link DownstreamTransport}: every request is answered synchronously by a handler.
 * {@code initialize} is answered with a valid 2025-11-25 result unless the handler answers it.
 * Records every method sent (requests and notifications) in order, and every {@link #respond} reply.
 * {@link #fireServerMessage} plays a server-initiated message to the listeners, synchronously, as a
 * transport's reader thread would.
 */
public final class StubDownstreamTransport implements DownstreamTransport {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    public final List<String> sent = new CopyOnWriteArrayList<>();
    public final List<JsonNode> sentParams = new CopyOnWriteArrayList<>();
    public final List<JsonRpcMessage> responded = new CopyOnWriteArrayList<>();
    private final List<Consumer<JsonRpcMessage>> serverListeners = new CopyOnWriteArrayList<>();
    private final BiFunction<String, JsonNode, JsonRpcMessage> handler;
    private final List<Runnable> restartListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> lostListeners = new CopyOnWriteArrayList<>();

    public StubDownstreamTransport(BiFunction<String, JsonNode, JsonRpcMessage> handler) {
        this.handler = handler;
    }

    /** A server whose {@code tools/list} returns {@code toolsJson} (a JSON array) in one page. */
    public static StubDownstreamTransport withTools(String toolsJson) {
        return new StubDownstreamTransport((method, params) ->
                "tools/list".equals(method) ? result("{\"tools\":" + toolsJson + "}") : null);
    }

    public static Response result(String json) {
        return new Response(IntNode.valueOf(1), MAPPER.readTree(json));
    }

    public void fireConnectionLost() {
        lostListeners.forEach(Runnable::run);
    }

    public void fireRestart() {
        restartListeners.forEach(Runnable::run);
    }

    public void fireServerMessage(JsonRpcMessage message) {
        serverListeners.forEach(l -> l.accept(message));
    }

    @Override public void start() {}

    @Override
    public CompletableFuture<JsonRpcMessage> request(String method, JsonNode params, Duration timeout) {
        sent.add(method);
        sentParams.add(params == null ? MAPPER.nullNode() : params);
        JsonRpcMessage answer = handler.apply(method, params);
        if (answer == null && "initialize".equals(method)) {
            answer = result("{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}},"
                    + "\"serverInfo\":{\"name\":\"stub\",\"version\":\"1\"}}");
        }
        if (answer == null) throw new IllegalStateException("stub has no answer for " + method);
        return CompletableFuture.completedFuture(answer);
    }

    @Override public void notify(String method, JsonNode params) { sent.add(method); }
    @Override public void onServerMessage(Consumer<JsonRpcMessage> listener) { serverListeners.add(listener); }
    @Override public void onRestart(Runnable listener) { restartListeners.add(listener); }
    @Override public void onConnectionLost(Runnable listener) { lostListeners.add(listener); }
    @Override public void respond(JsonRpcMessage response) { responded.add(response); }
    @Override public void close() {}
}
