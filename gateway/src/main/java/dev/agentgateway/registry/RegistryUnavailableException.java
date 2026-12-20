package dev.agentgateway.registry;

/** The registry's store could not answer (database down, timeout, unexpected error). */
public class RegistryUnavailableException extends RuntimeException {
    public RegistryUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
