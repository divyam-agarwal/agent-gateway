package dev.agentgateway.downstream;

import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_UNAVAILABLE;
import static dev.agentgateway.jsonrpc.GatewayErrors.error;

import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * An MCP client session to one downstream server over a {@link DownstreamTransport}.
 *
 * <p>Security properties:
 * <ul>
 *   <li>Nothing but the handshake is forwarded unless the session is initialised. When the transport
 *       signals a restart (respawned child, dropped HTTP session) the session is closed at once and
 *       calls fail fast with {@code -32001} until a fresh {@code initialize} /
 *       {@code notifications/initialized} handshake has completed: a respawned server is
 *       uninitialised, and talking to it before {@code initialize} is a protocol violation.
 *   <li>A handshake started for an earlier restart cannot reopen the session after a later one.
 *   <li>Downstream answers to {@code tools/call} are returned unchanged (fail closed: never rewritten
 *       into a success). {@code tools/list} pagination is bounded against servers that never stop.
 * </ul>
 *
 * <p>Blocking methods block only the caller's (virtual) thread; nothing is chained onto transport
 * futures, and restart listeners do no blocking work.
 */
public class DownstreamClient {
    private static final Logger log = LoggerFactory.getLogger(DownstreamClient.class);

    static final String PROTOCOL_VERSION = "2025-11-25";
    static final int MAX_TOOL_PAGES = 100;
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final String serverId;
    private final DownstreamTransport transport;
    private final Duration timeout;

    private final ReentrantLock state = new ReentrantLock();
    /** Incremented by every restart signal; a handshake only counts for the generation it began in. */
    private long generation; // guarded by state
    private long handshakeInFlight = -1; // generation of the running handshake, or -1; guarded by state
    private boolean started; // guarded by state
    private volatile boolean ready;

    public DownstreamClient(String serverId, DownstreamTransport transport, Duration timeout) {
        this.serverId = serverId;
        this.transport = transport;
        this.timeout = timeout;
        transport.onRestart(this::onRestart);
    }

    public String serverId() {
        return serverId;
    }

    public Duration timeout() {
        return timeout;
    }

    /** True while an initialised session is open; false before connect and between restart and re-handshake. */
    public boolean isAvailable() {
        return ready;
    }

    /** Starts the transport and performs the MCP handshake. Throws if either fails. */
    public void connect() throws IOException {
        long gen;
        state.lock();
        try {
            if (started) throw new IllegalStateException("already connected");
            transport.start();
            started = true;
            gen = generation;
            handshakeInFlight = gen;
        } finally {
            state.unlock();
        }
        runHandshake(gen);
    }

    /** All tools the server offers, following {@code nextCursor}. Throws if unavailable or on any error page. */
    public List<JsonNode> listTools() throws IOException {
        List<JsonNode> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        for (int page = 0; page < MAX_TOOL_PAGES; page++) {
            if (!ready) {
                triggerHandshake();
                throw new IOException("downstream " + serverId + " is unavailable");
            }
            ObjectNode params = null;
            if (cursor != null) {
                params = JSON.objectNode();
                params.put("cursor", cursor);
            }
            JsonNode result = resultOf(send("tools/list", params), "tools/list");
            JsonNode pageTools = result.get("tools");
            if (pageTools == null || !pageTools.isArray()) {
                throw new IOException("downstream " + serverId + " sent a tools/list result without a tools array");
            }
            pageTools.forEach(tools::add);
            JsonNode next = result.get("nextCursor");
            if (next == null || next.isNull()) return tools;
            if (!next.isString()) {
                log.warn("downstream {} sent a non-string nextCursor; tool list truncated", serverId);
                return tools;
            }
            cursor = next.asString();
            if (!seenCursors.add(cursor)) {
                log.warn("downstream {} repeated a tools/list cursor; tool list truncated", serverId);
                return tools;
            }
        }
        log.warn("downstream {} still paginating tools/list after {} pages; tool list truncated", serverId, MAX_TOOL_PAGES);
        return tools;
    }

    /**
     * Calls a tool by its downstream (un-namespaced) name. Returns the downstream's message as-is, or
     * a gateway {@code ErrorResponse} with a null id ({@code -32001}/{@code -32002}/{@code -32003}).
     */
    public JsonRpcMessage callTool(String toolName, JsonNode arguments) {
        if (!ready) {
            triggerHandshake();
            return unavailable();
        }
        ObjectNode params = JSON.objectNode();
        params.put("name", toolName);
        if (arguments != null) params.set("arguments", arguments);
        return send("tools/call", params);
    }

    // ---- handshake ----------------------------------------------------------------------------

    /** Transport listener: closes the session immediately, then re-handshakes off the transport's thread. */
    private void onRestart() {
        state.lock();
        try {
            generation++;
            ready = false;
        } finally {
            state.unlock();
        }
        log.warn("downstream {} restarted or lost its session; re-initializing", serverId);
        triggerHandshake();
    }

    /** Starts a background handshake unless one is already running for the current generation. */
    private void triggerHandshake() {
        long gen;
        state.lock();
        try {
            if (!started || ready || handshakeInFlight == generation) return;
            gen = generation;
            handshakeInFlight = gen;
        } finally {
            state.unlock();
        }
        Thread.ofVirtual().name("mcp-handshake-" + serverId).start(() -> {
            try {
                runHandshake(gen);
            } catch (IOException e) {
                log.warn("re-initialization of downstream {} failed: {}", serverId, e.getMessage());
            }
        });
    }

    private void runHandshake(long gen) throws IOException {
        boolean ok = false;
        try {
            handshake();
            ok = true;
        } finally {
            boolean current;
            state.lock();
            try {
                if (handshakeInFlight == gen) handshakeInFlight = -1;
                current = generation == gen;
                if (ok && current) ready = true;
            } finally {
                state.unlock();
            }
            if (ok && current) log.info("downstream {} initialized", serverId);
        }
    }

    private void handshake() throws IOException {
        ObjectNode params = JSON.objectNode();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.putObject("capabilities");
        params.putObject("clientInfo").put("name", "agent-gateway").put("version", "0.1.0");
        JsonNode result = resultOf(send("initialize", params), "initialize");
        JsonNode version = result.get("protocolVersion");
        if (version == null || !version.isString() || !PROTOCOL_VERSION.equals(version.asString())) {
            throw new IOException("downstream " + serverId + " does not speak MCP " + PROTOCOL_VERSION
                    + " (offered " + version + ")");
        }
        transport.notify("notifications/initialized", null);
    }

    // ---- plumbing -----------------------------------------------------------------------------

    /** Blocks the caller until the transport answers; transport futures always complete normally. */
    private JsonRpcMessage send(String method, JsonNode params) {
        try {
            return transport.request(method, params, timeout).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unavailable();
        } catch (ExecutionException e) {
            return unavailable(); // contract says this cannot happen; fail closed if it does
        }
    }

    private JsonNode resultOf(JsonRpcMessage answer, String method) throws IOException {
        if (answer instanceof Response r && r.result() != null && r.result().isObject()) return r.result();
        if (answer instanceof ErrorResponse e) {
            throw new IOException("downstream " + serverId + " " + method + " failed: " + e.code() + " " + e.message());
        }
        throw new IOException("downstream " + serverId + " sent a malformed " + method + " result");
    }

    private static ErrorResponse unavailable() {
        return error(null, DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
    }
}
