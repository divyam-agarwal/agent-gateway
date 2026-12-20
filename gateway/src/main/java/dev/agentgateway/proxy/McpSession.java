package dev.agentgateway.proxy;

import java.time.Instant;

/**
 * One agent's MCP session with the gateway. The id is an unguessable bearer value (in M1, before
 * inbound auth, it is the only thing tying requests to a session), so it is never logged.
 */
public record McpSession(String id, String protocolVersion, Instant createdAt) {
    @Override
    public String toString() {
        return "McpSession[protocolVersion=" + protocolVersion + ", createdAt=" + createdAt + "]";
    }
}
