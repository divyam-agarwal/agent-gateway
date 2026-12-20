package dev.agentgateway.proxy;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The tools the gateway offers agents: every available downstream's tools, renamed
 * {@code <serverId>.<toolName>} (ADR-0004). Policy keys on these names, so resolution must be
 * unambiguous: server ids contain no dots, and a name is split on its first dot only, so a downstream
 * tool named {@code files.read} on {@code fs} is {@code fs.files.read} and nothing else.
 *
 * <p>Reads see an immutable snapshot that refreshes replace atomically, so a reader never sees a
 * half-built catalog. A server that is unavailable or whose tool list fails contributes no tools; a
 * server's tools are re-read after each successful (re-)handshake.
 */
@Component
public class ToolCatalog {
    private static final Logger log = LoggerFactory.getLogger(ToolCatalog.class);

    public record Route(String serverId, String toolName) {}

    /** Per server: its tools by downstream name, in the order the server listed them. Never mutated. */
    private record Snapshot(Map<String, Map<String, ObjectNode>> byServer) {}

    private final DownstreamRegistry registry;
    private final ReentrantLock refreshing = new ReentrantLock();
    private volatile Snapshot snapshot = new Snapshot(Map.of());

    public ToolCatalog(DownstreamRegistry registry) {
        this.registry = registry;
        // A server that (re-)initializes may offer different tools, or none were known (down at startup).
        registry.onServerInitialized(this::refresh);
        refresh();
    }

    /** Copies of every tool, each renamed {@code serverId + "." + name}; all other fields unchanged. */
    public List<JsonNode> namespacedTools() {
        List<JsonNode> out = new ArrayList<>();
        snapshot.byServer().forEach((serverId, tools) -> tools.forEach((name, tool) -> {
            ObjectNode copy = tool.deepCopy();
            copy.put("name", serverId + "." + name);
            out.add(copy);
        }));
        return out;
    }

    /** Splits on the first dot; empty unless that server is in the catalog with that tool. */
    public Optional<Route> resolve(String namespacedName) {
        int dot = namespacedName.indexOf('.');
        if (dot <= 0) return Optional.empty();
        String serverId = namespacedName.substring(0, dot);
        String toolName = namespacedName.substring(dot + 1);
        Map<String, ObjectNode> tools = snapshot.byServer().get(serverId);
        if (tools == null || !tools.containsKey(toolName)) return Optional.empty();
        return Optional.of(new Route(serverId, toolName));
    }

    /** Rebuilds the whole catalog from every registered server. */
    public void refresh() {
        refreshing.lock();
        try {
            Map<String, Map<String, ObjectNode>> byServer = new LinkedHashMap<>();
            for (DownstreamClient client : registry.all()) {
                byServer.put(client.serverId(), load(client));
            }
            snapshot = new Snapshot(Collections.unmodifiableMap(byServer));
        } finally {
            refreshing.unlock();
        }
    }

    /** Re-reads one server's tools; the rest of the catalog is kept. Unknown ids are ignored. */
    public void refresh(String serverId) {
        Optional<DownstreamClient> client = registry.get(serverId);
        if (client.isEmpty()) return;
        refreshing.lock();
        try {
            Map<String, Map<String, ObjectNode>> byServer = new LinkedHashMap<>();
            for (DownstreamClient c : registry.all()) {
                byServer.put(c.serverId(), c.serverId().equals(serverId)
                        ? load(c)
                        : snapshot.byServer().getOrDefault(c.serverId(), Map.of()));
            }
            snapshot = new Snapshot(Collections.unmodifiableMap(byServer));
        } finally {
            refreshing.unlock();
        }
    }

    private static Map<String, ObjectNode> load(DownstreamClient client) {
        if (!client.isAvailable()) {
            log.warn("downstream {} is unavailable; its tools are not offered", client.serverId());
            return Map.of();
        }
        List<JsonNode> listed;
        try {
            listed = client.listTools();
        } catch (IOException e) {
            log.warn("could not list tools of downstream {}; its tools are not offered: {}", client.serverId(), e.getMessage());
            return Map.of();
        }
        Map<String, ObjectNode> tools = new LinkedHashMap<>();
        for (int i = 0; i < listed.size(); i++) {
            JsonNode tool = listed.get(i);
            JsonNode name = tool.isObject() ? tool.get("name") : null;
            if (name == null || !name.isString() || name.asString().isEmpty()) {
                log.warn("downstream {} tool #{} has no usable name; skipped", client.serverId(), i);
                continue;
            }
            // toString() renders the name JSON-quoted, so control characters cannot forge log lines.
            if (tools.putIfAbsent(name.asString(), (ObjectNode) tool.deepCopy()) != null) {
                log.warn("downstream {} lists tool {} more than once; keeping the first", client.serverId(), name);
            }
        }
        return Collections.unmodifiableMap(tools);
    }
}
