package dev.agentgateway.downstream;

import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_TIMEOUT;
import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_UNAVAILABLE;
import static dev.agentgateway.jsonrpc.GatewayErrors.RESULT_TOO_LARGE;
import static dev.agentgateway.jsonrpc.GatewayErrors.error;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import dev.agentgateway.jsonrpc.JsonRpcCodec;
import dev.agentgateway.jsonrpc.JsonRpcException;
import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * MCP Streamable HTTP client transport (spec 2025-11-25) to one downstream server.
 *
 * <p>Security properties:
 * <ul>
 *   <li>Every request goes out under a transport-generated id, and only a response carrying that
 *       exact id completes the call: a downstream cannot answer for a call it was not asked.
 *   <li>Nothing from the downstream is buffered past {@code maxMessageBytes}: a JSON body or a single
 *       SSE event's data over the cap fails the call with {@code -32003} and the response body is
 *       aborted, not drained, so an endless body costs neither memory nor time.
 *   <li>Fail closed: connection errors, non-2xx statuses, unexpected content types, malformed or
 *       mismatched responses and streams that end before the response all yield {@code -32001};
 *       never a fabricated result.
 *   <li>A 404 to a request that carried the session id means the server dropped the session: the id
 *       is cleared and {@code onRestart} listeners run so the caller re-initializes.
 *   <li>The caller never blocks on the network: each exchange runs on its own virtual thread, and the
 *       timeout runs from the call and aborts the exchange when it fires.
 * </ul>
 *
 * <p>The server-to-client GET listening stream and SSE resumability are not used.
 */
public final class HttpDownstreamTransport implements DownstreamTransport {
    private static final Logger log = LoggerFactory.getLogger(HttpDownstreamTransport.class);

    static final String PROTOCOL_VERSION = "2025-11-25";
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String VERSION_HEADER = "MCP-Protocol-Version";
    private static final String ACCEPT = "application/json, text/event-stream";
    /** MCP: a session id consists only of visible ASCII characters (0x21–0x7E). */
    private static final Pattern VALID_SESSION_ID = Pattern.compile("[\\x21-\\x7E]+");
    private static final Pattern VALID_PROTOCOL_VERSION = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    /** Wait for response headers on notifications/responses, which have no caller-supplied timeout. */
    private static final Duration ONE_WAY_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DELETE_TIMEOUT = Duration.ofSeconds(5);
    /** Longest timeout honoured; larger values (or overflowing ones) are clamped. */
    private static final Duration MAX_TIMEOUT = Duration.ofDays(1);
    /** Notification/response POSTs in flight per transport; beyond this, one-way sends are dropped. */
    static final int MAX_ONE_WAY_IN_FLIGHT = 64;
    private static final String INITIALIZED = "notifications/initialized";

    /** Request timeouts for all HTTP transports; cancelled timers are removed so answered calls hold no memory. */
    private static final ScheduledThreadPoolExecutor TIMEOUTS = newTimeoutScheduler();

    private static ScheduledThreadPoolExecutor newTimeoutScheduler() {
        var scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "http-timeouts");
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private final URI endpoint;
    private final HttpClient client;
    private final int maxMessageBytes;
    private final JsonRpcCodec codec = new JsonRpcCodec();
    private final IdRemapper ids = new IdRemapper();
    private final ConcurrentHashMap<Long, Call> pending = new ConcurrentHashMap<>();
    private final List<Consumer<JsonRpcMessage>> serverListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> restartListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> lostListeners = new CopyOnWriteArrayList<>();
    private final ExecutorService exchanges =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("http-downstream-", 0).factory());
    private final AtomicReference<String> sessionId = new AtomicReference<>();
    /** Sent as {@code MCP-Protocol-Version}; the version the last handshake negotiated. */
    private volatile String protocolVersion = PROTOCOL_VERSION;

    private final Object lifecycle = new Object();
    private volatile boolean started;
    private volatile boolean closed;
    /** Bounds concurrent notification/response POSTs, so a slow downstream cannot pile them up. */
    private final Semaphore oneWaySlots = new Semaphore(MAX_ONE_WAY_IN_FLIGHT);
    /**
     * Completes (never exceptionally) once the latest {@code notifications/initialized} POST has
     * finished. Requests wait for it, so the lifecycle notification reaches the server before the
     * requests issued after it; all other one-way sends are unordered and never delay requests.
     */
    private volatile CompletableFuture<Void> initializedSent = CompletableFuture.completedFuture(null);

    public HttpDownstreamTransport(URI endpoint, HttpClient client, int maxMessageBytes) {
        if (maxMessageBytes <= 0) throw new IllegalArgumentException("maxMessageBytes must be positive");
        String scheme = endpoint.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("endpoint must be an http(s) URI");
        }
        this.endpoint = endpoint;
        this.client = client;
        this.maxMessageBytes = maxMessageBytes;
    }

    /** Nothing to connect: HTTP is connectionless until the first request. Enables the transport. */
    @Override
    public void start() {
        synchronized (lifecycle) {
            if (started || closed) throw new IllegalStateException("already started or closed");
            started = true;
        }
    }

    @Override
    public CompletableFuture<JsonRpcMessage> request(String method, JsonNode params, Duration timeout) {
        if (!started || closed) return CompletableFuture.completedFuture(unavailable());
        long id = ids.next();
        var future = new CompletableFuture<JsonRpcMessage>();
        var call = new Call(id, method, future);
        pending.put(id, call);
        // Every completing path goes through finish(), which unregisters before completing, so no
        // observer of a completed future can see it still pending.
        ScheduledFuture<?> timer = TIMEOUTS.schedule(
                () -> finish(call, error(null, DOWNSTREAM_TIMEOUT, "Downstream timed out")),
                clamp(timeout).toNanos(), NANOSECONDS);
        // However the call ends (answer, timeout, close, caller cancellation): free the timer and
        // abort an exchange still in progress.
        future.whenComplete((m, e) -> {
            pending.remove(id, call);
            timer.cancel(false);
            call.abort();
        });
        // Re-check after registering: either close()'s sweep sees this call or we see the flag.
        if (closed) {
            finish(call, unavailable());
            return future;
        }
        String body = codec.write(new Request(JsonNodeFactory.instance.numberNode(id), method, params));
        CompletableFuture<Void> sendsBefore = initializedSent;
        // Pin the call to the session it was admitted on. Read later, on the exchange thread, a call
        // admitted before a session loss could go out on the successor session before its handshake
        // finished; pinned, it goes to the old session, which answers 404 (-32001, no new loss signal).
        String session = "initialize".equals(method) ? null : sessionId.get();
        try {
            exchanges.execute(() -> exchange(call, body, sendsBefore, session));
        } catch (RejectedExecutionException e) {
            finish(call, unavailable());
        }
        return future;
    }

    @Override
    public void notify(String method, JsonNode params) {
        sendOneWay(new Notification(method, params));
    }

    @Override
    public void respond(JsonRpcMessage response) {
        if (!(response instanceof Response) && !(response instanceof ErrorResponse)) {
            throw new IllegalArgumentException("respond() takes a Response or ErrorResponse");
        }
        sendOneWay(response);
    }

    @Override
    public void onServerMessage(Consumer<JsonRpcMessage> listener) {
        serverListeners.add(listener);
    }

    /** Runs when the downstream has dropped the session (HTTP 404), so the caller can re-initialize. */
    /** Sends the negotiated version in {@code MCP-Protocol-Version} on every later request. */
    @Override
    public void protocolVersionNegotiated(String version) {
        if (version == null || !VALID_PROTOCOL_VERSION.matcher(version).matches()) {
            throw new IllegalArgumentException("malformed protocol version");
        }
        protocolVersion = version;
    }

    @Override
    public void onRestart(Runnable listener) {
        restartListeners.add(listener);
    }

    /** Runs on session loss (HTTP 404), before the restart listeners and before the failing call completes. */
    @Override
    public void onConnectionLost(Runnable listener) {
        lostListeners.add(listener);
    }

    @Override
    public void close() {
        synchronized (lifecycle) {
            if (closed) return;
            closed = true;
        }
        pending.values().forEach(c -> finish(c, unavailable()));
        String session = sessionId.getAndSet(null);
        if (session != null) deleteSession(session);
        exchanges.shutdownNow();
    }

    /** Number of in-flight requests; for tests. */
    int pendingCount() {
        return pending.size();
    }

    // ---- request/response exchange -------------------------------------------------------------

    private void exchange(Call call, String body, CompletableFuture<Void> sendsBefore, String sentSession) {
        call.worker = Thread.currentThread();
        if (call.future.isDone()) return; // aborted before this thread was registered
        boolean initialize = "initialize".equals(call.method);
        try {
            sendsBefore.get();
            HttpResponse<InputStream> response = client.send(post(body, sentSession, !initialize), BodyHandlers.ofInputStream());
            // Closing an unfinished body cancels it rather than draining it.
            try (InputStream in = response.body()) {
                call.body = in;
                if (call.future.isDone()) return; // aborted while connecting; close() runs on exit
                handleResponse(call, response, in, sentSession, initialize);
            }
        } catch (InterruptedException e) {
            // Aborted by timeout, close() or cancellation; the call is already complete.
            finish(call, unavailable());
        } catch (ExecutionException e) {
            finish(call, unavailable()); // unreachable: initializedSent never completes exceptionally
        } catch (IOException | RuntimeException e) {
            if (!call.future.isDone()) {
                log.warn("request to downstream {} failed: {}", endpoint, sanitize(e.toString()));
            }
            finish(call, unavailable());
        }
    }

    private void handleResponse(Call call, HttpResponse<InputStream> response, InputStream in,
                                String sentSession, boolean initialize) throws IOException {
        int status = response.statusCode();
        if (status == 404 && sentSession != null) {
            boolean lost = sessionId.compareAndSet(sentSession, null);
            log.warn("downstream {} no longer knows our session (HTTP 404); session cleared", endpoint);
            // Restart listeners first, so whoever sees this call fail already sees the restart signal.
            if (lost) {
                fire(lostListeners, "connection-lost");
                fire(restartListeners, "restart");
            }
            finish(call, unavailable());
            return;
        }
        if (status < 200 || status > 299) {
            log.warn("downstream {} answered HTTP {} to {}", endpoint, status, call.logName);
            finish(call, unavailable());
            return;
        }
        if (initialize && !captureSession(response)) {
            finish(call, unavailable());
            return;
        }
        String type = mediaType(response);
        switch (type) {
            case "application/json" -> finish(call, readJsonBody(call, in));
            case "text/event-stream" -> finish(call, readEventStream(call, in));
            default -> {
                log.warn("downstream {} answered {} with unexpected content type '{}'", endpoint, call.logName, sanitize(type));
                finish(call, unavailable());
            }
        }
    }

    /** Stores the session id the server assigned, if any. False if the id is malformed. */
    private boolean captureSession(HttpResponse<?> response) {
        String assigned = response.headers().firstValue(SESSION_HEADER).orElse(null);
        if (assigned == null) {
            sessionId.set(null); // the server does not use sessions
            return true;
        }
        if (!VALID_SESSION_ID.matcher(assigned).matches()) {
            log.warn("downstream {} assigned a malformed session id; failing initialize", endpoint);
            return false;
        }
        sessionId.set(assigned);
        return true;
    }

    private JsonRpcMessage readJsonBody(Call call, InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(maxMessageBytes + 1);
        if (bytes.length > maxMessageBytes) return tooLarge(call);
        JsonRpcMessage message = parse(bytes);
        if (message != null && answers(call, message)) return message;
        log.warn("downstream {} sent a JSON body that is not the response to {}", endpoint, call.logName);
        return unavailable();
    }

    /**
     * Delivers events in order until the one that answers this call. Server-initiated requests and
     * notifications before it go to the listeners; the stream is abandoned once the answer arrives.
     */
    private JsonRpcMessage readEventStream(Call call, InputStream in) throws IOException {
        var events = new SseReader(in, maxMessageBytes);
        try {
            byte[] data;
            while ((data = events.next()) != null) {
                JsonRpcMessage message = parse(data);
                if (message == null) continue;
                switch (message) {
                    case Request r -> dispatchToListeners(r);
                    case Notification n -> dispatchToListeners(n);
                    default -> {
                        if (answers(call, message)) return message;
                        log.debug("dropping response not addressed to {} from downstream {}", call.logName, endpoint);
                    }
                }
            }
        } catch (SseReader.TooLarge e) {
            return tooLarge(call);
        }
        if (!call.future.isDone()) {
            log.warn("event stream from downstream {} ended before the response to {}", endpoint, call.logName);
        }
        return unavailable();
    }

    /** Only a response or error carrying exactly this call's wire id answers it. */
    private static boolean answers(Call call, JsonRpcMessage message) {
        JsonNode id = switch (message) {
            case Response r -> r.id();
            case ErrorResponse e -> e.id();
            default -> null;
        };
        return id != null && id.isIntegralNumber() && id.canConvertToLong() && id.longValue() == call.id;
    }

    private JsonRpcMessage parse(byte[] json) {
        try {
            return codec.parse(new String(json, UTF_8));
        } catch (JsonRpcException e) {
            log.warn("dropping malformed message from downstream {}: {}", endpoint, e.getMessage());
            return null;
        }
    }

    private ErrorResponse tooLarge(Call call) {
        log.warn("blocked downstream {} message larger than {} bytes (answer to {})", endpoint, maxMessageBytes, call.logName);
        return error(null, RESULT_TOO_LARGE, "Downstream message exceeds " + maxMessageBytes + " bytes");
    }

    /** Unregisters, then completes: only the path that wins the removal completes the call. */
    private void finish(Call call, JsonRpcMessage outcome) {
        if (pending.remove(call.id, call)) call.future.complete(outcome);
    }

    private void dispatchToListeners(JsonRpcMessage message) {
        for (Consumer<JsonRpcMessage> listener : serverListeners) {
            try {
                listener.accept(message);
            } catch (RuntimeException e) {
                log.warn("server-message listener failed", e);
            }
        }
    }

    private void fire(List<Runnable> listeners, String kind) {
        if (closed) return;
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.warn("{} listener failed", kind, e);
            }
        }
    }

    // ---- one-way sends and session teardown ----------------------------------------------------

    /**
     * POSTs a notification or response on its own virtual thread; failures are logged. At most
     * {@link #MAX_ONE_WAY_IN_FLIGHT} are in flight; past that the message is dropped with a WARN, so a
     * chatty caller and a slow downstream cannot grow memory or threads without bound.
     */
    private void sendOneWay(JsonRpcMessage message) {
        String kind = message.getClass().getSimpleName();
        if (!started || closed) {
            log.warn("downstream {} transport is not open; dropping outbound {}", endpoint, kind);
            return;
        }
        if (!oneWaySlots.tryAcquire()) {
            log.warn("{} one-way sends already in flight to downstream {}; dropping outbound {}",
                    MAX_ONE_WAY_IN_FLIGHT, endpoint, kind);
            return;
        }
        String body = codec.write(message);
        var done = new CompletableFuture<Void>();
        if (message instanceof Notification n && INITIALIZED.equals(n.method())) initializedSent = done;
        try {
            exchanges.execute(() -> {
                try {
                    postOneWay(body, kind);
                } finally {
                    oneWaySlots.release();
                    done.complete(null);
                }
            });
        } catch (RejectedExecutionException e) {
            oneWaySlots.release();
            done.complete(null);
        }
    }

    private void postOneWay(String body, String kind) {
        HttpRequest request = HttpRequest.newBuilder(post(body, sessionId.get(), true), (n, v) -> true)
                .timeout(ONE_WAY_TIMEOUT)
                .build();
        try {
            HttpResponse<InputStream> response = client.send(request, BodyHandlers.ofInputStream());
            response.body().close();
            if (response.statusCode() != 202) {
                log.warn("downstream {} answered HTTP {} to outbound {}", endpoint, response.statusCode(), kind);
            }
        } catch (IOException e) {
            log.warn("sending {} to downstream {} failed: {}", kind, endpoint, sanitize(e.toString()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void deleteSession(String session) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(DELETE_TIMEOUT)
                .header(SESSION_HEADER, session)
                .header(VERSION_HEADER, protocolVersion)
                .DELETE()
                .build();
        try {
            client.send(request, BodyHandlers.ofInputStream()).body().close();
        } catch (IOException e) {
            log.debug("ending session at downstream {} failed: {}", endpoint, sanitize(e.toString()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- helpers -------------------------------------------------------------------------------

    private HttpRequest post(String body, String session, boolean withVersion) {
        HttpRequest.Builder b = HttpRequest.newBuilder(endpoint)
                .header("Content-Type", "application/json")
                .header("Accept", ACCEPT)
                .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8));
        if (session != null) b.header(SESSION_HEADER, session);
        if (withVersion) b.header(VERSION_HEADER, protocolVersion);
        return b.build();
    }

    /** Lower-cased media type without parameters; empty if absent. */
    private static String mediaType(HttpResponse<?> response) {
        String value = response.headers().firstValue("Content-Type").orElse("");
        int semi = value.indexOf(';');
        return (semi < 0 ? value : value.substring(0, semi)).trim().toLowerCase(Locale.ROOT);
    }

    private static Duration clamp(Duration timeout) {
        return timeout.isNegative() ? Duration.ZERO : timeout.compareTo(MAX_TIMEOUT) > 0 ? MAX_TIMEOUT : timeout;
    }

    /** Downstream-controlled text: strip control characters so it cannot forge log lines. */
    private static String sanitize(String s) {
        return s.replaceAll("\\p{Cntrl}", "?");
    }

    private static ErrorResponse unavailable() {
        return error(null, DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
    }

    // ---- types ---------------------------------------------------------------------------------

    private static final class Call {
        final long id;
        final String method;
        /** {@link #method} made safe to log. */
        final String logName;
        final CompletableFuture<JsonRpcMessage> future;
        volatile Thread worker;
        volatile InputStream body;

        Call(long id, String method, CompletableFuture<JsonRpcMessage> future) {
            this.id = id;
            this.method = method;
            this.logName = sanitize(method);
            this.future = future;
        }

        /**
         * Stops an exchange still in progress once the call is complete. The worker publishes the body
         * and then re-checks completion, so either this sees the body or the worker sees completion.
         */
        void abort() {
            Thread w = worker;
            if (w != null && w != Thread.currentThread()) w.interrupt();
            InputStream in = body;
            if (in != null && w != Thread.currentThread()) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // aborting anyway
                }
            }
        }
    }

    /**
     * Parses a {@code text/event-stream} body into the data of each event, never holding more than
     * {@code maxDataBytes} of one event's data. Lines end in CRLF, LF or CR; {@code data:} lines are
     * joined with {@code \n}; comments and the {@code event}, {@code id} and {@code retry} fields are
     * ignored. An event cut off by the end of the stream is discarded.
     */
    static final class SseReader {
        static final class TooLarge extends IOException {
            TooLarge() {
                super("event data exceeds cap");
            }
        }

        private final InputStream in;
        private final int maxDataBytes;
        /** A line may hold the whole data plus the "data: " prefix. */
        private final int maxLineBytes;
        private final byte[] buf = new byte[8192];
        private int pos;
        private int limit;
        private boolean skipLf;

        SseReader(InputStream in, int maxDataBytes) {
            this.in = in;
            this.maxDataBytes = maxDataBytes;
            this.maxLineBytes = maxDataBytes + "data: ".length();
        }

        /** The next non-empty event's data, or null at end of stream. */
        byte[] next() throws IOException {
            var data = new ByteArrayOutputStream();
            boolean hasData = false;
            byte[] line;
            while ((line = nextLine()) != null) {
                if (line.length == 0) {
                    if (hasData) return data.toByteArray();
                    continue;
                }
                if (line[0] == ':') continue; // comment
                int colon = indexOf(line, (byte) ':');
                if (colon != 4 || !startsWithData(line)) continue; // only "data:" matters here
                int start = colon + 1;
                if (start < line.length && line[start] == ' ') start++;
                int add = line.length - start + (hasData ? 1 : 0);
                if (data.size() + add > maxDataBytes) throw new TooLarge();
                if (hasData) data.write('\n');
                data.write(line, start, line.length - start);
                hasData = true;
            }
            return null;
        }

        private static boolean startsWithData(byte[] line) {
            return line[0] == 'd' && line[1] == 'a' && line[2] == 't' && line[3] == 'a';
        }

        private static int indexOf(byte[] line, byte b) {
            for (int i = 0; i < line.length; i++) if (line[i] == b) return i;
            return -1;
        }

        /** One line without its terminator; null at end of stream (a trailing partial line is dropped). */
        private byte[] nextLine() throws IOException {
            var out = new ByteArrayOutputStream();
            while (true) {
                if (pos == limit) {
                    int n = in.read(buf);
                    if (n < 0) return null;
                    pos = 0;
                    limit = n;
                    if (n == 0) continue;
                }
                if (skipLf) {
                    skipLf = false;
                    if (buf[pos] == '\n') {
                        pos++;
                        continue;
                    }
                }
                int start = pos;
                while (pos < limit && buf[pos] != '\n' && buf[pos] != '\r') pos++;
                int n = pos - start;
                if (out.size() + n > maxLineBytes) throw new TooLarge();
                out.write(buf, start, n);
                if (pos < limit) {
                    skipLf = buf[pos] == '\r';
                    pos++;
                    return out.toByteArray();
                }
            }
        }
    }
}
