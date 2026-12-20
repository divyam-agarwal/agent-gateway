package dev.agentgateway.proxy;

import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.jsonrpc.JsonRpcCodec;
import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;

/**
 * The agents' long-lived {@code GET /mcp} event streams, at most one per session (ADR-0003), and the
 * downstream→agent notifications relayed on them. A new stream for a session replaces the old one
 * (reconnect = replace), so an agent whose connection died unnoticed can reconnect at once.
 *
 * <p>Nothing here blocks its caller: {@link #send} and {@link #broadcast} only enqueue onto a bounded
 * per-stream outbox ({@value #OUTBOX_CAPACITY} events; overflow is dropped), and each stream has its
 * own virtual writer thread, so a slow or dead agent cannot stall a transport thread or other agents.
 * A stream whose write fails is unregistered and completed. Streams end with their session
 * (DELETE, expiry) and are unregistered when the connection completes, errors or times out.
 * Every {@link #HEARTBEAT} an SSE comment is written to each stream, so a vanished agent is noticed
 * (and its session may open a new stream) without waiting for the next notification.
 *
 * <p>{@code notifications/tools/list_changed} from any downstream is coalesced: the first starts a
 * {@link #LIST_CHANGED_WINDOW} window, after which every server that changed in it is re-listed
 * (off the transport thread) and then one {@code notifications/tools/list_changed} goes to every
 * stream. Other downstream notifications are not relayed.
 */
@Component
public class AgentEventStreams implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AgentEventStreams.class);

    static final Duration LIST_CHANGED_WINDOW = Duration.ofMillis(250);
    static final Duration HEARTBEAT = Duration.ofSeconds(30);
    static final int OUTBOX_CAPACITY = 32;
    private static final String LIST_CHANGED = "notifications/tools/list_changed";

    private final JsonRpcCodec codec = new JsonRpcCodec();
    private final Map<String, Stream> streams = new ConcurrentHashMap<>();
    private final SessionManager sessions;
    private final ToolCatalog catalog;
    private final Duration listChangedWindow;
    private final Set<String> changedServers = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean flushScheduled = new AtomicBoolean();
    private final Thread maintenance;

    @Autowired
    public AgentEventStreams(SessionManager sessions, ToolCatalog catalog, DownstreamRegistry registry) {
        this(sessions, catalog, registry, LIST_CHANGED_WINDOW, HEARTBEAT);
    }

    AgentEventStreams(SessionManager sessions, ToolCatalog catalog, DownstreamRegistry registry,
            Duration listChangedWindow, Duration heartbeat) {
        this.sessions = sessions;
        this.catalog = catalog;
        this.listChangedWindow = listChangedWindow;
        sessions.onEnded(this::complete);
        // A (re-)handshake may mean a restarted server with different tools: tell the agents.
        registry.onServerInitialized(this::toolsChanged);
        registry.onServerNotification((serverId, n) -> {
            if (LIST_CHANGED.equals(n.method())) {
                toolsChanged(serverId);
            } else {
                log.debug("downstream {} notification not relayed to agents", serverId);
            }
        });
        this.maintenance = Thread.ofVirtual().name("agent-streams-maintenance").start(() -> maintain(heartbeat));
    }

    /**
     * Makes {@code emitter} the session's stream, completing any stream it replaces. The swap is one
     * atomic map update, so concurrent registrations and broadcasts always see exactly one stream for
     * the session: the last registration wins and every earlier one is completed. The new emitter is
     * unregistered when it completes, errors or times out.
     */
    public void register(String sessionId, SseEmitter emitter) {
        Stream stream = new Stream(sessionId, emitter);
        emitter.onCompletion(() -> unregister(stream));
        emitter.onTimeout(() -> unregister(stream));
        emitter.onError(e -> unregister(stream));
        // Spring sends the response headers with the first write; without one the agent would wait
        // for headers until the first notification or heartbeat.
        stream.offer(SseEmitter.event().comment("open"));
        stream.start();
        Stream replaced = streams.put(sessionId, stream);
        if (replaced != null) {
            log.debug("agent event stream replaced by a newer GET for the same session");
            replaced.end();
        }
    }
    /** Queues the message for the session's stream, if it has one. Never blocks or throws. */
    public void send(String sessionId, JsonRpcMessage message) {
        Stream stream = streams.get(sessionId);
        if (stream != null) stream.offer(message(message));
    }

    /** Queues the message for every stream. Never blocks or throws. */
    public void broadcast(JsonRpcMessage message) {
        String json = codec.write(message);
        streams.values().forEach(s -> s.offer(message(json)));
    }

    /** Ends the session's stream, if any. */
    public void complete(String sessionId) {
        Stream stream = streams.remove(sessionId);
        if (stream != null) stream.end();
    }

    @Override
    public void close() {
        maintenance.interrupt();
        new ArrayList<>(streams.keySet()).forEach(this::complete);
    }

    /** Registered streams; for tests. */
    int streamCount() {
        return streams.size();
    }

    /** Whether the session has a registered stream; for tests. */
    boolean hasStream(String sessionId) {
        return streams.containsKey(sessionId);
    }

    // ---- list_changed coalescing -----------------------------------------------------------------

    /** Transport thread: only records the change and, if none is pending, starts a flush. */
    void toolsChanged(String serverId) {
        changedServers.add(serverId);
        if (flushScheduled.compareAndSet(false, true)) {
            Thread.ofVirtual().name("list-changed-flush").start(this::flushAfterWindow);
        }
    }

    /**
     * Changes arriving after {@code flushScheduled} is cleared start a new window; if this flush has
     * already taken them, that one finds nothing and sends nothing. Changes arriving during the
     * re-list start a new window too, so the agent hears of them after the catalog has caught up.
     */
    private void flushAfterWindow() {
        try {
            Thread.sleep(listChangedWindow);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        flushScheduled.set(false);
        List<String> servers = new ArrayList<>();
        for (String serverId : changedServers) {
            if (changedServers.remove(serverId)) servers.add(serverId);
        }
        if (servers.isEmpty()) return;
        for (String serverId : servers) {
            try {
                catalog.refresh(serverId);
            } catch (RuntimeException e) {
                log.warn("re-listing tools of downstream {} failed", serverId, e);
            }
        }
        broadcast(new Notification(LIST_CHANGED, null));
    }

    // ---- per-stream writer -----------------------------------------------------------------------

    private void unregister(Stream stream) {
        if (streams.remove(stream.sessionId, stream)) stream.writer.interrupt();
    }

    private void maintain(Duration heartbeat) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(heartbeat);
            } catch (InterruptedException e) {
                return;
            }
            try {
                sessions.sweepExpired(); // ends idle sessions, which completes their streams
                streams.values().forEach(s -> s.offer(SseEmitter.event().comment("keepalive")));
            } catch (RuntimeException e) {
                log.warn("event stream maintenance failed", e);
            }
        }
    }

    /** One line of JSON from the codec, so the payload cannot add SSE fields of its own. */
    private SseEventBuilder message(JsonRpcMessage message) {
        return message(codec.write(message));
    }

    private static SseEventBuilder message(String json) {
        return SseEmitter.event().name("message").data(json);
    }

    private final class Stream {
        final String sessionId;
        final SseEmitter emitter;
        final BlockingQueue<SseEventBuilder> outbox = new ArrayBlockingQueue<>(OUTBOX_CAPACITY);
        final Thread writer;

        Stream(String sessionId, SseEmitter emitter) {
            this.sessionId = sessionId;
            this.emitter = emitter;
            this.writer = Thread.ofVirtual().name("agent-stream-writer").unstarted(this::write);
        }

        void start() {
            writer.start();
        }

        void offer(SseEventBuilder event) {
            if (!outbox.offer(event)) log.debug("agent event stream outbox full; event dropped");
        }

        private void write() {
            try {
                while (true) {
                    emitter.send(outbox.take());
                }
            } catch (InterruptedException e) {
                // unregistered
            } catch (IOException | RuntimeException e) {
                log.debug("agent event stream write failed; closing it: {}", e.toString());
                if (streams.remove(sessionId, this)) end();
            }
        }

        void end() {
            writer.interrupt();
            try {
                emitter.complete();
            } catch (RuntimeException e) {
                log.debug("completing agent event stream failed: {}", e.toString());
            }
        }
    }
}
