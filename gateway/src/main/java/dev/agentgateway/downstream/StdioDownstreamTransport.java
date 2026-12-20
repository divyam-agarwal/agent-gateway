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
import java.io.OutputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Talks newline-delimited JSON-RPC to an MCP server running as a child process.
 *
 * <p>Security properties:
 * <ul>
 *   <li>The child gets a scrubbed environment ({@code PATH} plus the configured variables only), so
 *       gateway secrets in the parent's environment never reach downstream code.
 *   <li>Every request goes out under a transport-generated id; agent ids never reach the child.
 *   <li>No line from the child is buffered past {@code maxMessageBytes}: an oversized line is
 *       discarded up to its newline and the matching call fails with {@code -32003}.
 *   <li>A crash fails every in-flight call with {@code -32001} at once (fail closed, no hang until
 *       timeout) and the process is restarted with exponential backoff; while it is down, requests
 *       fail immediately rather than queue.
 * </ul>
 */
public final class StdioDownstreamTransport implements DownstreamTransport {
    private static final Logger log = LoggerFactory.getLogger(StdioDownstreamTransport.class);

    private static final Duration INITIAL_BACKOFF = Duration.ofMillis(200);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(5);
    /** A child that ran at least this long before dying restarts from the initial backoff again. */
    private static final Duration STABLE_UPTIME = Duration.ofSeconds(10);
    private static final Duration DESTROY_GRACE = Duration.ofSeconds(2);
    /** How long a process-exit event waits for stdout to drain, so replies already written are delivered. */
    private static final Duration DRAIN_ON_EXIT = Duration.ofMillis(500);
    /** Bytes of an oversized line kept to look for its top-level id. */
    private static final int ID_SCAN_PREFIX_BYTES = 4096;
    private static final int STDERR_LINE_BYTES = 8192;
    /** Messages queued for a child's stdin; past this, requests fail with -32001 rather than block. */
    private static final int WRITE_QUEUE_CAPACITY = 1024;

    /** Request timeouts for all stdio transports; cancelled timers are removed so answered calls hold no memory. */
    private static final ScheduledThreadPoolExecutor TIMEOUTS = newTimeoutScheduler();

    private static ScheduledThreadPoolExecutor newTimeoutScheduler() {
        var scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "stdio-timeouts");
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static final JsonMapper SCAN_MAPPER = JsonMapper.builder().build();

    private final List<String> command;
    private final Map<String, String> env;
    private final int maxMessageBytes;
    private final JsonRpcCodec codec = new JsonRpcCodec();
    private final IdRemapper ids = new IdRemapper();
    private final ConcurrentHashMap<Long, Pending> pending = new ConcurrentHashMap<>();
    private final List<Consumer<JsonRpcMessage>> serverListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> restartListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> lostListeners = new CopyOnWriteArrayList<>();

    private final ReentrantLock lifecycle = new ReentrantLock();
    /** The live child, or null while down or restarting. Written under {@link #lifecycle}. */
    private volatile Child current;
    private volatile boolean closed;
    private boolean started; // guarded by lifecycle
    private Duration backoff = INITIAL_BACKOFF; // guarded by lifecycle

    public StdioDownstreamTransport(List<String> command, Map<String, String> env, int maxMessageBytes) {
        if (command.isEmpty()) throw new IllegalArgumentException("command must not be empty");
        if (maxMessageBytes <= 0) throw new IllegalArgumentException("maxMessageBytes must be positive");
        this.command = List.copyOf(command);
        this.env = Map.copyOf(env);
        this.maxMessageBytes = maxMessageBytes;
    }

    @Override
    public void start() throws IOException {
        lifecycle.lock();
        try {
            if (started || closed) throw new IllegalStateException("already started or closed");
            current = spawn();
            started = true; // only once spawned, so a failed start can be retried
        } finally {
            lifecycle.unlock();
        }
    }

    @Override
    public CompletableFuture<JsonRpcMessage> request(String method, JsonNode params, Duration timeout) {
        Child child = current;
        if (closed || child == null || child.isDead()) {
            return CompletableFuture.completedFuture(unavailable());
        }
        long id = ids.next();
        var future = new CompletableFuture<JsonRpcMessage>();
        var entry = new Pending(id, future, child);
        pending.put(id, entry);
        // Every completing path goes through finish(), which unregisters before completing, so no
        // observer of a completed future can see it still pending, and a late reply is dropped.
        ScheduledFuture<?> timer = TIMEOUTS.schedule(
                () -> finish(entry, error(null, DOWNSTREAM_TIMEOUT, "Downstream timed out")),
                timeout.toNanos(), NANOSECONDS);
        // Covers caller cancellation, and frees the timer early once the call is answered.
        future.whenComplete((m, e) -> {
            pending.remove(id, entry);
            timer.cancel(false);
        });
        // Re-check after registering: either the crash sweep sees this entry or we see the flag.
        if (closed || child.isDead()) {
            finish(entry, unavailable());
            return future;
        }
        // Enqueue only: a child that stops reading stdin must not block the caller past its timeout,
        // which already runs from here regardless of write progress.
        if (!child.enqueue(codec.write(new Request(JsonNodeFactory.instance.numberNode(id), method, params)))) {
            log.warn("write queue to downstream {} is full; failing request", command.getFirst());
            finish(entry, unavailable());
        }
        return future;
    }

    @Override
    public void notify(String method, JsonNode params) {
        sendBestEffort(new Notification(method, params));
    }

    @Override
    public void respond(JsonRpcMessage response) {
        if (!(response instanceof Response) && !(response instanceof ErrorResponse)) {
            throw new IllegalArgumentException("respond() takes a Response or ErrorResponse");
        }
        sendBestEffort(response);
    }

    @Override
    public void onServerMessage(Consumer<JsonRpcMessage> listener) {
        serverListeners.add(listener);
    }

    @Override
    public void onRestart(Runnable listener) {
        restartListeners.add(listener);
    }

    @Override
    public void onConnectionLost(Runnable listener) {
        lostListeners.add(listener);
    }

    @Override
    public void close() {
        Child child;
        lifecycle.lock();
        try {
            if (closed) return;
            closed = true;
            child = current;
            current = null;
        } finally {
            lifecycle.unlock();
        }
        if (child != null && child.markDead()) {
            child.destroy(true);
        }
        pending.values().forEach(p -> finish(p, unavailable()));
    }

    /** Number of in-flight requests; for tests. */
    int pendingCount() {
        return pending.size();
    }

    // ---- process lifecycle ---------------------------------------------------------------------

    private Child spawn() throws IOException {
        var pb = new ProcessBuilder(command);
        Map<String, String> childEnv = pb.environment();
        childEnv.clear();
        String path = System.getenv("PATH");
        if (path != null) childEnv.put("PATH", path);
        childEnv.putAll(env);
        Process process = pb.start();
        Child child = new Child(process);
        child.writer = Thread.ofVirtual().name("stdio-in-" + process.pid()).start(child::writeLoop);
        child.reader = Thread.ofVirtual().name("stdio-out-" + process.pid()).start(() -> readLoop(child));
        Thread.ofVirtual().name("stdio-err-" + process.pid()).start(() -> drainStderr(child));
        process.onExit().thenRun(() -> Thread.ofVirtual().start(() -> {
            try {
                child.reader.join(DRAIN_ON_EXIT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            handleExit(child);
        }));
        log.info("started downstream {} (pid {})", command.getFirst(), process.pid());
        return child;
    }

    private void handleExit(Child child) {
        if (!child.markDead()) return;
        // Before sweeping and before respawning: callers must stop sending before a fresh,
        // uninitialised child can exist. close() marks the child dead first, so it never gets here.
        if (!closed) runAll(lostListeners, "connection-lost");
        child.destroy(false);
        pending.values().forEach(p -> {
            if (p.child() == child) finish(p, unavailable());
        });
        Duration delay;
        lifecycle.lock();
        try {
            if (current == child) current = null;
            if (closed) return;
            if (child.uptime().compareTo(STABLE_UPTIME) >= 0) backoff = INITIAL_BACKOFF;
            delay = nextBackoff();
        } finally {
            lifecycle.unlock();
        }
        log.warn("downstream {} (pid {}) exited; restarting in {} ms", command.getFirst(), child.process.pid(), delay.toMillis());
        scheduleRestart(delay);
    }

    /** Returns the current backoff and doubles it for next time. Caller holds {@link #lifecycle}. */
    private Duration nextBackoff() {
        Duration delay = backoff;
        Duration doubled = backoff.multipliedBy(2);
        backoff = doubled.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : doubled;
        return delay;
    }

    private void scheduleRestart(Duration delay) {
        Thread.ofVirtual().name("stdio-restart").start(() -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                return;
            }
            Duration retryIn;
            lifecycle.lock();
            try {
                if (closed) return;
                try {
                    current = spawn();
                    retryIn = null;
                } catch (IOException e) {
                    retryIn = nextBackoff();
                    log.warn("restart of downstream {} failed; retrying in {} ms: {}", command.getFirst(), retryIn.toMillis(), e.toString());
                }
            } finally {
                lifecycle.unlock();
            }
            if (retryIn != null) {
                scheduleRestart(retryIn);
                return;
            }
            runAll(restartListeners, "restart");
        });
    }

    private static void runAll(List<Runnable> listeners, String kind) {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.warn("{} listener failed", kind, e);
            }
        }
    }

    // ---- reading -------------------------------------------------------------------------------

    private void readLoop(Child child) {
        var lines = new BoundedLineReader(child.process.getInputStream(), maxMessageBytes, ID_SCAN_PREFIX_BYTES);
        try {
            BoundedLineReader.Line line;
            while ((line = lines.next()) != null) {
                if (line.oversized()) {
                    handleOversized(child, line.bytes());
                } else {
                    handleLine(child, new String(line.bytes(), UTF_8));
                }
            }
        } catch (IOException e) {
            log.debug("stdout of downstream {} closed", command.getFirst(), e);
        } finally {
            handleExit(child);
        }
    }

    private void handleLine(Child child, String line) {
        if (line.isBlank()) return;
        JsonRpcMessage message;
        try {
            message = codec.parse(line);
        } catch (JsonRpcException e) {
            log.warn("dropping malformed message from downstream {}: {}", command.getFirst(), e.getMessage());
            return;
        }
        switch (message) {
            case Request r -> dispatchToListeners(r);
            case Notification n -> dispatchToListeners(n);
            case Response r -> completePending(child, r.id(), r);
            case ErrorResponse e -> {
                if (e.id() == null) {
                    log.warn("dropping id-less error from downstream {}: {} {}", command.getFirst(), e.code(), sanitize(e.message()));
                } else {
                    completePending(child, e.id(), e);
                }
            }
        }
    }

    private void completePending(Child child, JsonNode id, JsonRpcMessage message) {
        Pending p = id.isIntegralNumber() && id.canConvertToLong() ? pending.get(id.longValue()) : null;
        if (p == null || p.child() != child) {
            log.debug("dropping response with unknown or expired id {} from downstream {}", id, command.getFirst());
            return;
        }
        finish(p, message);
    }

    /** Unregisters, then completes: only the path that wins the removal completes the call. */
    private void finish(Pending p, JsonRpcMessage outcome) {
        if (pending.remove(p.id(), p)) p.future().complete(outcome);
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

    /**
     * Fails the call an oversized line belongs to. The id is taken from the line's top-level
     * {@code id} if it appears within the kept prefix; otherwise the oldest call to this child is
     * failed, since some call must be the one waiting for it. Oversized server-initiated messages are
     * dropped.
     */
    private void handleOversized(Child child, byte[] prefix) {
        PrefixScan scan = PrefixScan.of(prefix);
        if (scan.hasMethod()) {
            log.warn("dropping oversized server-initiated message from downstream {}", command.getFirst());
            return;
        }
        Long key = scan.id();
        if (key == null) {
            key = pending.entrySet().stream()
                    .filter(e -> e.getValue().child() == child)
                    .map(Map.Entry::getKey)
                    .min(Long::compare)
                    .orElse(null);
        }
        Pending p = key == null ? null : pending.get(key);
        log.warn("blocked downstream {} message larger than {} bytes (id {})", command.getFirst(), maxMessageBytes, key);
        if (p != null && p.child() == child) {
            finish(p, error(null, RESULT_TOO_LARGE,
                    "Downstream message exceeds " + maxMessageBytes + " bytes"));
        }
    }

    private void drainStderr(Child child) {
        var lines = new BoundedLineReader(child.process.getErrorStream(), STDERR_LINE_BYTES, STDERR_LINE_BYTES);
        try {
            BoundedLineReader.Line line;
            while ((line = lines.next()) != null) {
                if (log.isDebugEnabled()) {
                    log.debug("downstream {} stderr: {}{}", command.getFirst(),
                            sanitize(new String(line.bytes(), UTF_8)), line.oversized() ? " [truncated]" : "");
                }
            }
        } catch (IOException e) {
            log.debug("stderr of downstream {} closed", command.getFirst(), e);
        }
    }

    /** Child output is untrusted: strip control characters so it cannot forge log lines. */
    private static String sanitize(String s) {
        if (s == null) return "";
        String t = s.length() > 200 ? s.substring(0, 200) + "..." : s;
        return t.replaceAll("\\p{Cntrl}", "?");
    }

    // ---- writing -------------------------------------------------------------------------------

    private void sendBestEffort(JsonRpcMessage message) {
        Child child = current;
        if (closed || child == null || child.isDead()) {
            log.warn("downstream {} is down; dropping outbound {}", command.getFirst(), message.getClass().getSimpleName());
            return;
        }
        if (!child.enqueue(codec.write(message))) {
            log.warn("write queue to downstream {} is full; dropping outbound {}", command.getFirst(), message.getClass().getSimpleName());
        }
    }

    private static ErrorResponse unavailable() {
        return error(null, DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
    }

    // ---- types ---------------------------------------------------------------------------------

    private record Pending(long id, CompletableFuture<JsonRpcMessage> future, Child child) {}

    /** One process generation. Pending calls are tied to the generation they were written to. */
    private static final class Child {
        final Process process;
        final OutputStream stdin;
        final BlockingQueue<String> outbound = new LinkedBlockingQueue<>(WRITE_QUEUE_CAPACITY);
        final AtomicBoolean dead = new AtomicBoolean();
        final long startedNanos = System.nanoTime();
        volatile Thread reader;
        volatile Thread writer;

        Child(Process process) {
            this.process = process;
            this.stdin = process.getOutputStream();
        }

        boolean isDead() {
            return dead.get();
        }

        /** True for the one caller that transitions this child to dead. */
        boolean markDead() {
            return dead.compareAndSet(false, true);
        }

        Duration uptime() {
            return Duration.ofNanos(System.nanoTime() - startedNanos);
        }

        /** Non-blocking; false if the queue is full or the child is dead. */
        boolean enqueue(String json) {
            return !isDead() && outbound.offer(json);
        }

        /**
         * The only thread that writes stdin, so a child that stops reading blocks just this thread.
         * Codec output is compact JSON (newlines inside strings are escaped): one message is one line.
         */
        void writeLoop() {
            try {
                while (!isDead()) {
                    String json = outbound.take();
                    stdin.write(json.getBytes(UTF_8));
                    stdin.write('\n');
                    stdin.flush();
                }
            } catch (InterruptedException e) {
                // child died or transport closed
            } catch (IOException e) {
                log.debug("stdin of downstream (pid {}) closed: {}", process.pid(), e.toString());
            }
            outbound.clear();
            try {
                stdin.close();
            } catch (IOException ignored) {
                // already broken by the child exiting
            }
        }

        /** SIGTERM the process and its descendants (e.g. what npx spawned), SIGKILL after the grace period. */
        void destroy(boolean waitForExit) {
            List<ProcessHandle> descendants = process.descendants().toList();
            outbound.clear();
            Thread w = writer;
            if (w != null) w.interrupt();
            // stdin is closed by the writer thread on its way out: closing it here would wait on the
            // stream's lock, which a writer stuck on a full pipe holds until the process dies.
            process.destroy();
            descendants.forEach(ProcessHandle::destroy);
            Runnable reap = () -> {
                try {
                    if (!process.waitFor(DESTROY_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
                descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            };
            if (waitForExit) reap.run();
            else Thread.ofVirtual().start(reap);
        }
    }

    /** Top-level {@code id}/{@code method} found in the kept prefix of an oversized line. */
    private record PrefixScan(Long id, boolean hasMethod) {
        static PrefixScan of(byte[] prefix) {
            Long id = null;
            boolean hasMethod = false;
            try (JsonParser p = SCAN_MAPPER.createParser(prefix)) {
                if (p.nextToken() != JsonToken.START_OBJECT) return new PrefixScan(null, false);
                while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                    String name = p.currentName();
                    JsonToken value = p.nextToken();
                    if ("method".equals(name)) {
                        hasMethod = true;
                    } else if ("id".equals(name) && id == null && value == JsonToken.VALUE_NUMBER_INT
                            && p.getNumberType() != JsonParser.NumberType.BIG_INTEGER) {
                        id = p.getLongValue();
                    }
                    p.skipChildren();
                }
            } catch (JacksonException truncated) {
                // The prefix ends mid-value; use whatever was seen before it.
            }
            return new PrefixScan(id, hasMethod);
        }
    }

    /**
     * Reads {@code \n}-terminated lines without ever holding more than {@code maxBytes} of one line.
     * Past the cap the line is consumed to its newline and only its first {@code keepWhenOversized}
     * bytes are returned, flagged oversized. A trailing partial line at EOF is discarded.
     */
    static final class BoundedLineReader {
        record Line(byte[] bytes, boolean oversized) {}

        private final InputStream in;
        private final int maxBytes;
        private final int keepWhenOversized;
        private final byte[] buf = new byte[8192];
        private int pos;
        private int limit;

        BoundedLineReader(InputStream in, int maxBytes, int keepWhenOversized) {
            this.in = in;
            this.maxBytes = maxBytes;
            this.keepWhenOversized = Math.min(keepWhenOversized, maxBytes);
        }

        Line next() throws IOException {
            var out = new ByteArrayOutputStream();
            boolean oversized = false;
            long length = 0;
            while (true) {
                if (pos == limit) {
                    int n = in.read(buf);
                    if (n <= 0) return null;
                    pos = 0;
                    limit = n;
                }
                int start = pos;
                while (pos < limit && buf[pos] != '\n') pos++;
                int n = pos - start;
                if (!oversized && length + n > maxBytes) {
                    oversized = true;
                    byte[] sofar = out.toByteArray();
                    out.reset();
                    out.write(sofar, 0, Math.min(sofar.length, keepWhenOversized));
                }
                if (oversized) {
                    out.write(buf, start, Math.min(n, keepWhenOversized - out.size()));
                } else {
                    out.write(buf, start, n);
                }
                length += n;
                if (pos < limit) {
                    pos++; // consume '\n'
                    byte[] bytes = out.toByteArray();
                    if (!oversized && bytes.length > 0 && bytes[bytes.length - 1] == '\r') {
                        bytes = Arrays.copyOf(bytes, bytes.length - 1);
                    }
                    return new Line(bytes, oversized);
                }
            }
        }
    }
}
