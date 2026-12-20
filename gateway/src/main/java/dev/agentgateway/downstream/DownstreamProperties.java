package dev.agentgateway.downstream;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One {@code gateway.downstreams[*]} entry. Validated on construction, so a bad entry fails startup.
 *
 * <p>Server ids may not contain dots: namespaced tool names are split on the first dot, so a dotted
 * id could make two different (server, tool) pairs share one name and let a policy written for one
 * match the other (ADR-0004).
 */
public record DownstreamProperties(
        String id, Transport transport, List<String> command, Map<String, String> env, URI url, Duration timeout) {

    public enum Transport { STDIO, HTTP }

    public static final Pattern SERVER_ID = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    public DownstreamProperties {
        if (id == null || !SERVER_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("downstream id \"" + id + "\" must match " + SERVER_ID.pattern());
        }
        if (transport == null) {
            throw new IllegalArgumentException("downstream " + id + ": transport is required (STDIO or HTTP)");
        }
        command = command == null ? List.of() : List.copyOf(command);
        env = env == null ? Map.of() : Map.copyOf(env);
        timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("downstream " + id + ": timeout must be positive");
        }
        switch (transport) {
            case STDIO -> {
                if (command.isEmpty()) throw new IllegalArgumentException("downstream " + id + ": STDIO needs a command");
            }
            case HTTP -> {
                if (url == null) throw new IllegalArgumentException("downstream " + id + ": HTTP needs a url");
            }
        }
    }
}
