package dev.agentgateway.downstream;

import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_UNAVAILABLE;
import static dev.agentgateway.jsonrpc.GatewayErrors.METHOD_NOT_PERMITTED;
import static dev.agentgateway.jsonrpc.GatewayErrors.error;

import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.concurrent.locks.ReentrantReadWriteLock;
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
 *   <li>Nothing but the handshake is forwarded unless the session is initialised. The transport's
 *       connection-lost signal closes the session before a replacement can exist; calls then fail
 *       fast with {@code -32001} until the restart signal has arrived and a fresh {@code initialize}
 *       / {@code notifications/initialized} handshake has completed: a respawned server is
 *       uninitialised, and talking to it before {@code initialize} is a protocol violation.
 *   <li>The readiness check and the hand-off to the transport happen under a read lock that the
 *       connection-lost signal takes exclusively, so a call admitted before the loss has been handed
 *       to the old connection before the loss signal returns, and never reaches the successor.
 *   <li>A handshake started for an earlier connection cannot reopen the session after a later one.
 *   <li>Only allow-listed protocol versions are accepted.
 *   <li>Downstream answers to {@code tools/call} are returned unchanged (fail closed: never rewritten
 *       into a success). {@code tools/list} pagination is bounded against servers that never stop.
 *   <li>Server-initiated traffic (ADR-0003): every request (sampling, elicitation, roots, anything) is
 *       refused with {@code -32601}; the gateway declares no client capabilities, and a downstream must
 *       not drive the agent's model or user without policy. Logging notifications are dropped.
 *       Progress is relayed only for a call that asked for it, under a token the gateway generated:
 *       the agent's token never reaches the downstream, and a downstream cannot address progress to a
 *       call it was not given a token for.
 * </ul>
 *
 * <p>Blocking methods block only the caller's (virtual) thread; nothing is chained onto transport
 * futures, and restart listeners do no blocking work.
 */
public class DownstreamClient {
    private static final Logger log = LoggerFactory.getLogger(DownstreamClient.class);

    static final String PROTOCOL_VERSION = "2025-11-25";
    /** Versions a downstream may answer with; anything else is refused (the server stays unavailable). */
    static final Set<String> ACCEPTED_PROTOCOL_VERSIONS = Set.of("2025-11-25", "2025-06-18");
    static final int MAX_TOOL_PAGES = 100;
    static final Duration ON_DEMAND_RETRY_GAP = Duration.ofSeconds(1);
    /** Longer progress messages are relayed without their {@code message}, bounding what a call buffers. */
    static final int MAX_PROGRESS_MESSAGE_CHARS = 1024;
    private static final String PROGRESS = "notifications/progress";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    /** Where progress for one in-flight call goes: the agent's own token, and the call's relay. */
    private record ProgressRoute(JsonNode agentToken, Consumer<Notification> relay) {}

    private final String serverId;
    private final DownstreamTransport transport;
    private final Duration timeout;

    /**
     * Read: check readiness and hand a call to the transport. Write: every state change. The
     * connection-lost listener takes the write lock, so it waits for admitted calls to be handed off.
     */
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();
    /** Bumped by every connection-lost and restart signal; a handshake only counts in the generation it began in. */
    private long generation; // guarded by gate
    private long handshakeInFlight = -1; // generation of the running handshake, or -1; guarded by gate
    private boolean started; // guarded by gate
    /** Lost and not yet replaced: no handshake may start, as it could only reach the dead connection. */
    private boolean awaitingRestart; // guarded by gate
    private volatile boolean ready;
    private Long lastFailedHandshake; // System.nanoTime() of the last failed handshake, or null; guarded by gate
    private final List<Runnable> initializedListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<Notification>> notificationListeners = new CopyOnWriteArrayList<>();
    /** Gateway-generated progress token ⇒ route, for calls in flight only. */
    private final Map<String, ProgressRoute> progressRoutes = new ConcurrentHashMap<>();

    public DownstreamClient(String serverId, DownstreamTransport transport, Duration timeout) {
        this.serverId = serverId;
        this.transport = transport;
        this.timeout = timeout;
        transport.onConnectionLost(this::onConnectionLost);
        transport.onRestart(this::onRestart);
        transport.onServerMessage(this::onServerMessage);
    }

    public String serverId() {
        return serverId;
    }

    public Duration timeout() {
        return timeout;
    }

    /** True while an initialised session is open; false before connect and from connection loss until re-handshake. */
    public boolean isAvailable() {
        return ready;
    }

    /**
     * Runs after every successful handshake (connect, re-handshake, on-demand recovery), on the thread
     * that completed it, with the client already available. May block (e.g. to re-list tools).
     */
    public void onInitialized(Runnable listener) {
        initializedListeners.add(listener);
    }

    /**
     * Receives the downstream's notifications other than progress and logging (e.g.
     * {@code notifications/tools/list_changed}). Runs on the transport's thread: must not block.
     */
    public void onNotification(Consumer<Notification> listener) {
        notificationListeners.add(listener);
    }

    /** Starts the transport and performs the MCP handshake. Throws if either fails. */
    public void connect() throws IOException {
        long gen;
        gate.writeLock().lock();
        try {
            if (started) throw new IllegalStateException("already connected");
            transport.start();
            started = true;
            gen = generation;
            handshakeInFlight = gen;
        } finally {
            gate.writeLock().unlock();
        }
        runHandshake(gen);
    }

    /** All tools the server offers, following {@code nextCursor}. Throws if unavailable or on any error page. */
    public List<JsonNode> listTools() throws IOException {
        List<JsonNode> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        for (int page = 0; page < MAX_TOOL_PAGES; page++) {
            ObjectNode params = null;
            if (cursor != null) {
                params = JSON.objectNode();
                params.put("cursor", cursor);
            }
            CompletableFuture<JsonRpcMessage> answer = sendIfReady("tools/list", params);
            if (answer == null) throw new IOException("downstream " + serverId + " is unavailable");
            JsonNode result = resultOf(await(answer), "tools/list");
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
        return callTool(toolName, arguments, null);
    }

    /**
     * As {@link #callTool(String, JsonNode)}, also forwarding the agent's {@code _meta} object.
     * {@code arguments} and {@code meta} are sent unchanged (null omits them), except that
     * {@code meta.progressToken} is removed: the agent's token never reaches a downstream.
     */
    public JsonRpcMessage callTool(String toolName, JsonNode arguments, JsonNode meta) {
        return callTool(toolName, arguments, meta, null);
    }

    /**
     * As {@link #callTool(String, JsonNode, JsonNode)}, relaying progress. If {@code onProgress} is
     * non-null and {@code meta.progressToken} is a string or integer, the downstream is sent a fresh
     * gateway-generated token instead, and each {@code notifications/progress} it sends with that token
     * while the call is in flight is passed to {@code onProgress} carrying the agent's token and only
     * {@code progress}, {@code total} and {@code message}. {@code onProgress} runs on the transport's
     * thread, before the call returns, and must not block.
     */
    public JsonRpcMessage callTool(String toolName, JsonNode arguments, JsonNode meta, Consumer<Notification> onProgress) {
        ObjectNode params = JSON.objectNode();
        params.put("name", toolName);
        if (arguments != null) params.set("arguments", arguments);
        String gatewayToken = null;
        if (meta instanceof ObjectNode agentMeta) {
            ObjectNode sentMeta = agentMeta.deepCopy();
            JsonNode agentToken = sentMeta.remove("progressToken");
            if (onProgress != null && isProgressToken(agentToken)) {
                gatewayToken = "gw-" + UUID.randomUUID();
                sentMeta.put("progressToken", gatewayToken);
                progressRoutes.put(gatewayToken, new ProgressRoute(agentToken, onProgress));
            }
            params.set("_meta", sentMeta);
        } else if (meta != null) {
            params.set("_meta", meta);
        }
        try {
            CompletableFuture<JsonRpcMessage> answer = sendIfReady("tools/call", params);
            return answer == null ? unavailable() : await(answer);
        } finally {
            if (gatewayToken != null) progressRoutes.remove(gatewayToken); // later progress is unknown, so dropped
        }
    }

    /** MCP progress tokens are strings or integers. */
    public static boolean isProgressToken(JsonNode token) {
        return token != null && (token.isString() || token.isIntegralNumber());
    }

    /**
     * Hands the request to the transport only if the session is open, atomically with respect to the
     * connection-lost signal. Returns null (and starts an on-demand handshake) when it is not.
     * {@code request()} only enqueues, so the read lock is held briefly and never across I/O waits.
     */
    private CompletableFuture<JsonRpcMessage> sendIfReady(String method, JsonNode params) {
        gate.readLock().lock();
        try {
            if (ready) return transport.request(method, params, timeout);
        } finally {
            gate.readLock().unlock();
        }
        triggerHandshake(true);
        return null;
    }

    /**
     * One synchronous connection attempt, for the registry's background retry: starts the transport
     * if it never started, then handshakes. Does nothing while a handshake is running or a restart is
     * awaited. Returns whether the client is available afterwards.
     */
    public boolean reconnect() {
        long gen;
        gate.writeLock().lock();
        try {
            if (ready) return true;
            if (awaitingRestart || handshakeInFlight == generation) return false;
            if (!started) {
                try {
                    transport.start();
                } catch (IOException | RuntimeException e) {
                    log.debug("downstream {} still cannot start: {}", serverId, e.toString());
                    return false;
                }
                started = true;
            }
            gen = generation;
            handshakeInFlight = gen;
        } finally {
            gate.writeLock().unlock();
        }
        try {
            runHandshake(gen);
        } catch (IOException e) {
            log.debug("downstream {} still unavailable: {}", serverId, e.getMessage());
        }
        return ready;
    }

    // ---- server-initiated traffic (ADR-0003) -----------------------------------------------------

    /** Transport listener, on the transport's thread: everything here is non-blocking. */
    private void onServerMessage(JsonRpcMessage message) {
        switch (message) {
            case Request r -> {
                log.info("refused server-initiated request {} from downstream {}", safe(r.method()), serverId);
                transport.respond(error(r.id(), METHOD_NOT_PERMITTED, "Not permitted by gateway"));
            }
            case Notification n when PROGRESS.equals(n.method()) -> relayProgress(n);
            case Notification n when "notifications/message".equals(n.method()) ->
                    log.debug("dropped logging notification from downstream {}", serverId);
            case Notification n -> notificationListeners.forEach(l -> {
                try {
                    l.accept(n);
                } catch (RuntimeException e) {
                    log.warn("notification listener for downstream {} failed", serverId, e);
                }
            });
            default -> log.debug("ignored unexpected {} from downstream {}", message.getClass().getSimpleName(), serverId);
        }
    }

    private void relayProgress(Notification n) {
        JsonNode params = n.params();
        JsonNode token = params == null ? null : params.get("progressToken");
        ProgressRoute route = token != null && token.isString() ? progressRoutes.get(token.asString()) : null;
        if (route == null) {
            log.debug("dropped progress for an unknown token from downstream {}", serverId);
            return;
        }
        JsonNode progress = params.get("progress");
        if (progress == null || !progress.isNumber()) {
            log.debug("dropped progress without a numeric progress value from downstream {}", serverId);
            return;
        }
        ObjectNode relayed = JSON.objectNode();
        relayed.set("progressToken", route.agentToken());
        relayed.set("progress", progress);
        JsonNode total = params.get("total");
        if (total != null && total.isNumber()) relayed.set("total", total);
        JsonNode text = params.get("message");
        if (text != null && text.isString() && text.asString().length() <= MAX_PROGRESS_MESSAGE_CHARS) {
            relayed.set("message", text);
        }
        route.relay().accept(new Notification(PROGRESS, relayed));
    }

    /** Downstream-supplied text for logs: JSON-quoted (so control characters are escaped), length capped. */
    private static String safe(String s) {
        String capped = s == null ? "null" : s.length() > 128 ? s.substring(0, 128) : s;
        return JSON.stringNode(capped).toString();
    }

    // ---- handshake ----------------------------------------------------------------------------

    /** Transport listener: closes the session before any successor connection exists. Never blocks on I/O. */
    private void onConnectionLost() {
        gate.writeLock().lock();
        try {
            generation++;
            ready = false;
            awaitingRestart = true;
        } finally {
            gate.writeLock().unlock();
        }
        log.warn("downstream {} connection lost; calls fail until it is re-initialized", serverId);
    }

    /** Transport listener: the successor exists; re-handshake off the transport's thread. */
    private void onRestart() {
        gate.writeLock().lock();
        try {
            generation++;
            ready = false;
            awaitingRestart = false;
        } finally {
            gate.writeLock().unlock();
        }
        log.warn("downstream {} restarted or lost its session; re-initializing", serverId);
        triggerHandshake(false);
    }

    /**
     * Starts a background handshake unless one is already running for the current generation. An
     * on-demand attempt (from a call while unavailable) is also skipped within
     * {@link #ON_DEMAND_RETRY_GAP} of the last failed handshake, so traffic to a dead server does not
     * turn into a stream of {@code initialize} requests.
     */
    private void triggerHandshake(boolean onDemand) {
        long gen;
        gate.writeLock().lock();
        try {
            if (!started || ready || awaitingRestart || handshakeInFlight == generation) return;
            if (onDemand && lastFailedHandshake != null
                    && System.nanoTime() - lastFailedHandshake < ON_DEMAND_RETRY_GAP.toNanos()) {
                return;
            }
            gen = generation;
            handshakeInFlight = gen;
        } finally {
            gate.writeLock().unlock();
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
            gate.writeLock().lock();
            try {
                if (handshakeInFlight == gen) handshakeInFlight = -1;
                current = generation == gen && !awaitingRestart;
                if (ok && current) ready = true;
                lastFailedHandshake = ok ? null : System.nanoTime();
            } finally {
                gate.writeLock().unlock();
            }
            if (ok && current) {
                log.info("downstream {} initialized", serverId);
                for (Runnable listener : initializedListeners) {
                    try {
                        listener.run();
                    } catch (RuntimeException e) {
                        log.warn("initialized listener for downstream {} failed", serverId, e);
                    }
                }
            }
        }
    }

    private void handshake() throws IOException {
        ObjectNode params = JSON.objectNode();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.putObject("capabilities");
        params.putObject("clientInfo").put("name", "agent-gateway").put("version", "0.1.0");
        JsonNode result = resultOf(await(transport.request("initialize", params, timeout)), "initialize");
        JsonNode version = result.get("protocolVersion");
        if (version == null || !version.isString() || !ACCEPTED_PROTOCOL_VERSIONS.contains(version.asString())) {
            throw new IOException("downstream " + serverId + " answered unsupported MCP protocol version " + version);
        }
        transport.protocolVersionNegotiated(version.asString());
        transport.notify("notifications/initialized", null);
    }

    // ---- plumbing -----------------------------------------------------------------------------

    /** Blocks the caller until the transport answers; transport futures always complete normally. */
    private static JsonRpcMessage await(CompletableFuture<JsonRpcMessage> answer) {
        try {
            return answer.get();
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
            throw new IOException("downstream " + serverId + " " + method + " failed: " + e.code() + " " + sanitize(e.message()));
        }
        throw new IOException("downstream " + serverId + " sent a malformed " + method + " result");
    }

    /** Downstream-controlled text ends up in exceptions that are logged: no control characters, capped. */
    private static String sanitize(String s) {
        if (s == null) return "";
        String t = s.length() > 200 ? s.substring(0, 200) + "..." : s;
        return t.replaceAll("\\p{Cntrl}", "?");
    }

    private static ErrorResponse unavailable() {
        return error(null, DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
    }
}
