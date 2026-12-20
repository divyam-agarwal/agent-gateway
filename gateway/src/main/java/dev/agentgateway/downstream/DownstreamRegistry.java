package dev.agentgateway.downstream;

import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The configured downstream servers, one {@link DownstreamClient} each, connected at startup.
 *
 * <p>Invalid or duplicate server ids fail startup: ids are the namespace that policy keys on, so an
 * ambiguous one must never be served. A server that cannot be reached at startup is logged and left
 * unavailable (its tools are absent from the catalog); the gateway still starts. A background retry
 * (capped exponential backoff, {@value #RETRY_MIN_SECONDS} s to {@value #RETRY_MAX_SECONDS} s) keeps
 * trying any unavailable server; on success the catalog re-lists its tools.
 */
@Component
public class DownstreamRegistry implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(DownstreamRegistry.class);
    static final int MAX_MESSAGE_BYTES = 1_048_576;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final long RETRY_MIN_SECONDS = 1;
    static final long RETRY_MAX_SECONDS = 30;

    private final Map<String, DownstreamClient> clients;
    private final List<DownstreamTransport> owned;
    private final List<Consumer<String>> initializedListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<String, Notification>> notificationListeners = new CopyOnWriteArrayList<>();
    /** One virtual thread per server retrying while it is unavailable; null for the test constructor. */
    private final ExecutorService retries;

    @Autowired
    public DownstreamRegistry(Environment environment) {
        List<DownstreamProperties> config = Binder.get(environment)
                .bind("gateway.downstreams", Bindable.listOf(DownstreamProperties.class))
                .orElse(List.of());
        rejectDuplicates(config);
        HttpClient http = null;
        List<DownstreamTransport> transports = new ArrayList<>();
        List<DownstreamClient> built = new ArrayList<>();
        for (DownstreamProperties p : config) {
            DownstreamTransport t = switch (p.transport()) {
                case STDIO -> new StdioDownstreamTransport(p.command(), p.env(), MAX_MESSAGE_BYTES);
                case HTTP -> {
                    if (http == null) {
                        http = HttpClient.newBuilder()
                                .version(HttpClient.Version.HTTP_1_1) // no h2c upgrade dance on plain http
                                .connectTimeout(CONNECT_TIMEOUT)
                                .executor(Executors.newVirtualThreadPerTaskExecutor())
                                .build();
                    }
                    yield new HttpDownstreamTransport(p.url(), http, MAX_MESSAGE_BYTES);
                }
            };
            transports.add(t);
            built.add(new DownstreamClient(p.id(), t, p.timeout()));
        }
        this.clients = index(built);
        this.owned = List.copyOf(transports);
        forwardInitialized();
        connectAll(built);
        this.retries = Executors.newVirtualThreadPerTaskExecutor();
        built.forEach(c -> retries.execute(() -> retryWhileUnavailable(c)));
    }

    /**
     * For callers that build and connect clients themselves (tests). The registry neither retries
     * nor closes them.
     */
    public DownstreamRegistry(List<DownstreamClient> clients) {
        this.clients = index(clients);
        this.owned = List.of();
        this.retries = null;
        forwardInitialized();
    }

    /**
     * Runs with a server's id after each successful (re-)handshake of that server, on the handshake's
     * thread; the tool catalog uses it to re-list the server's tools.
     */
    public void onServerInitialized(Consumer<String> listener) {
        initializedListeners.add(listener);
    }

    /**
     * Runs with a server's id and each notification it sends other than progress and logging (which
     * {@link DownstreamClient} handles itself). Runs on that server's transport thread: must not block.
     */
    public void onServerNotification(BiConsumer<String, Notification> listener) {
        notificationListeners.add(listener);
    }

    private void forwardInitialized() {
        for (DownstreamClient c : clients.values()) {
            c.onInitialized(() -> initializedListeners.forEach(l -> l.accept(c.serverId())));
            c.onNotification(n -> notificationListeners.forEach(l -> l.accept(c.serverId(), n)));
        }
    }

    /** Every configured server, available or not, in configuration order. */
    public Collection<DownstreamClient> all() {
        return clients.values();
    }

    public Optional<DownstreamClient> get(String id) {
        return Optional.ofNullable(clients.get(id));
    }

    @Override
    public void close() {
        if (retries != null) retries.shutdownNow(); // interrupts the retry loops' sleeps
        owned.forEach(DownstreamTransport::close);
    }

    /** Whether any background retry loop is still running; for tests. */
    boolean retrying() {
        return retries != null && !retries.isTerminated();
    }

    /**
     * Checks the server every {@value #RETRY_MIN_SECONDS} s while it is available; while it is not,
     * tries to reconnect with exponential backoff capped at {@value #RETRY_MAX_SECONDS} s. A success
     * fires the client's initialized listeners, which refresh the tool catalog.
     */
    private static void retryWhileUnavailable(DownstreamClient client) {
        Duration delay = Duration.ofSeconds(RETRY_MIN_SECONDS);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                return;
            }
            if (client.isAvailable() || client.reconnect()) {
                delay = Duration.ofSeconds(RETRY_MIN_SECONDS);
            } else {
                Duration doubled = delay.multipliedBy(2);
                delay = doubled.getSeconds() > RETRY_MAX_SECONDS ? Duration.ofSeconds(RETRY_MAX_SECONDS) : doubled;
            }
        }
    }

    private static void rejectDuplicates(List<DownstreamProperties> config) {
        var seen = new HashSet<String>();
        for (DownstreamProperties p : config) {
            if (!seen.add(p.id())) throw new IllegalStateException("duplicate downstream id \"" + p.id() + "\"");
        }
    }

    private static Map<String, DownstreamClient> index(List<DownstreamClient> clients) {
        Map<String, DownstreamClient> byId = new LinkedHashMap<>();
        for (DownstreamClient c : clients) {
            if (byId.putIfAbsent(c.serverId(), c) != null) {
                throw new IllegalStateException("duplicate downstream id \"" + c.serverId() + "\"");
            }
        }
        return Collections.unmodifiableMap(byId);
    }

    /** Connects in parallel so one slow server does not hold up the others' startup. */
    private static void connectAll(List<DownstreamClient> clients) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (DownstreamClient c : clients) {
                executor.execute(() -> {
                    try {
                        c.connect();
                        log.info("downstream {} connected", c.serverId());
                    } catch (IOException | RuntimeException e) {
                        log.warn("downstream {} unavailable at startup: {}", c.serverId(), e.getMessage());
                    }
                });
            }
        }
    }
}
