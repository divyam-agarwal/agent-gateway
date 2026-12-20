package dev.agentgateway.registry;

/** An agent with this client id is already registered in this tenant. */
public class AgentExistsException extends RuntimeException {
    public AgentExistsException(String tenantId, String clientId) {
        super("agent " + clientId + " already registered in tenant " + tenantId);
    }
}
