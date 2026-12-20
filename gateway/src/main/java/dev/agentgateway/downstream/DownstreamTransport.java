package dev.agentgateway.downstream;

import dev.agentgateway.jsonrpc.JsonRpcMessage;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;

/**
 * One connection to one downstream MCP server. Implementations own the wire ids: callers never pass
 * an agent's id, so agent-chosen ids can never reach (or collide on) the downstream.
 */
public interface DownstreamTransport extends AutoCloseable {

    void start() throws IOException;

    /**
     * Sends a request under a transport-generated id. The future always completes normally: with the
     * downstream's {@code Response}/{@code ErrorResponse} (carrying the wire id), or with a gateway
     * {@code ErrorResponse} whose id is null ({@code -32001} unavailable, {@code -32002} timeout,
     * {@code -32003} too large). The caller substitutes the agent's id.
     */
    CompletableFuture<JsonRpcMessage> request(String method, JsonNode params, Duration timeout);

    /** Best-effort: dropped (and logged) if the downstream is not up. */
    void notify(String method, JsonNode params);

    /** Receives server-initiated requests and notifications. Listeners run on the reader thread and must not block. */
    void onServerMessage(Consumer<JsonRpcMessage> listener);

    /** Runs after the transport has replaced a crashed downstream with a fresh one (not on the first start). */
    void onRestart(Runnable listener);

    /**
     * Runs synchronously the moment the transport knows the connection is gone (child exited, HTTP
     * session dropped): before in-flight calls are failed and before any replacement is started, so a
     * listener can stop new traffic before it could reach an uninitialised successor. Not run on
     * {@link #close()}. Listeners must not block.
     */
    void onConnectionLost(Runnable listener);

    /** Told the protocol version a handshake negotiated, before {@code notifications/initialized} is sent. */
    default void protocolVersionNegotiated(String version) {}

    /** Replies to a server-initiated request; {@code response} must be a {@code Response} or {@code ErrorResponse}. */
    void respond(JsonRpcMessage response);

    @Override
    void close();
}
