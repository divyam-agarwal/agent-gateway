package dev.agentgateway.proxy;

import dev.agentgateway.identity.CallerIdentity;
import java.time.Instant;
import java.util.Objects;

/**
 * One agent's MCP session with the gateway, owned by the principal that initialized it. Only that
 * principal can use it (ADR-0006): the id names the session, it does not authorize anyone. The id
 * is still unguessable and never logged, so {@link #toString()} omits it.
 */
public record McpSession(String id, String protocolVersion, Instant createdAt, CallerIdentity owner) {
    public McpSession {
        Objects.requireNonNull(owner, "owner");
    }

    @Override
    public String toString() {
        return "McpSession[protocolVersion=" + protocolVersion + ", createdAt=" + createdAt + ", owner=" + owner + "]";
    }
}
