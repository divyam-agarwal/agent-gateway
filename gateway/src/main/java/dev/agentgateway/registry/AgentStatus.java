package dev.agentgateway.registry;

/** Whether a registered agent may use {@code /mcp}. Only {@link #ACTIVE} passes. */
public enum AgentStatus {
    ACTIVE,
    REVOKED
}
