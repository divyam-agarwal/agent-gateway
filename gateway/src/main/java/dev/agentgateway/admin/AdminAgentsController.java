package dev.agentgateway.admin;

import dev.agentgateway.identity.CallerAuthentication;
import dev.agentgateway.registry.Agent;
import dev.agentgateway.registry.AgentExistsException;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.registry.AgentStatus;
import dev.agentgateway.registry.RegistryUnavailableException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped agent administration, reachable only with realm role {@code gateway-admin} in a token
 * issued to one of {@code gateway.admin-clients} ({@code SecurityConfig}). The role carries no tenant,
 * so every operation takes the tenant from the caller's validated token ({@code caller().tenantId()}) and never from the request: an admin cannot
 * name another tenant, and a client id that belongs to another tenant is simply "not found".
 * The admin's {@code sub} is recorded as {@code updatedBy}.
 *
 * <p>Field lengths are checked here, before the registry: the registry maps every database error to
 * "unavailable", so over-length input would otherwise look like an outage (503) instead of a 400.
 */
@RestController
@RequestMapping("/admin/agents")
public class AdminAgentsController {
    static final int MAX_CLIENT_ID = 255;
    static final int MAX_DISPLAY_NAME = 200;
    static final int MAX_OWNER_SUB = 255;

    /** A letter or digit first, so {@code .} and {@code ..} (path segments no URL can address) are refused. */
    private static final java.util.regex.Pattern CLIENT_ID = java.util.regex.Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9._:-]{0," + (MAX_CLIENT_ID - 1) + "}");

    private static final Logger log = LoggerFactory.getLogger(AdminAgentsController.class);

    /** Request body of {@code POST /admin/agents}. */
    public record RegisterRequest(String clientId, String displayName, String ownerSub) {}

    private final AgentRegistry registry;

    public AdminAgentsController(AgentRegistry registry) {
        this.registry = registry;
    }

    @PostMapping
    ResponseEntity<?> register(@RequestBody RegisterRequest request, CallerAuthentication admin) {
        String problem = validate("clientId", request.clientId(), MAX_CLIENT_ID);
        // Every registered agent must be addressable by /{clientId}/revoke: no '/', ';', '%', '\\',
        // whitespace or control characters (the path variable and the firewall would never match them).
        if (problem == null && !CLIENT_ID.matcher(request.clientId()).matches()) {
            problem = "clientId must start with a letter or digit and contain only letters, digits, "
                    + "'.', '_', ':' and '-'";
        }
        if (problem == null) problem = validate("displayName", request.displayName(), MAX_DISPLAY_NAME);
        if (problem == null) problem = validate("ownerSub", request.ownerSub(), MAX_OWNER_SUB);
        if (problem != null) {
            return error(HttpStatus.BAD_REQUEST, "invalid_request", problem);
        }
        Agent agent = registry.register(admin.caller().tenantId(), request.clientId(), request.displayName(),
                request.ownerSub(), admin.caller().userSub());
        return ResponseEntity.status(HttpStatus.CREATED).body(agent);
    }

    @GetMapping
    List<Agent> list(CallerAuthentication admin) {
        return registry.list(admin.caller().tenantId());
    }

    @GetMapping("/{clientId}")
    ResponseEntity<?> get(@PathVariable String clientId, CallerAuthentication admin) {
        return registry.find(admin.caller().tenantId(), clientId).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(AdminAgentsController::notFound);
    }

    @PostMapping("/{clientId}/revoke")
    ResponseEntity<?> revoke(@PathVariable String clientId, CallerAuthentication admin) {
        return setStatus(clientId, AgentStatus.REVOKED, admin);
    }

    @PostMapping("/{clientId}/reinstate")
    ResponseEntity<?> reinstate(@PathVariable String clientId, CallerAuthentication admin) {
        return setStatus(clientId, AgentStatus.ACTIVE, admin);
    }

    private ResponseEntity<?> setStatus(String clientId, AgentStatus status, CallerAuthentication admin) {
        return registry.setStatus(admin.caller().tenantId(), clientId, status, admin.caller().userSub())
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(AdminAgentsController::notFound);
    }

    @ExceptionHandler(AgentExistsException.class)
    ResponseEntity<?> exists(AgentExistsException e) {
        return error(HttpStatus.CONFLICT, "agent_exists", "an agent with this clientId is already registered");
    }

    @ExceptionHandler(RegistryUnavailableException.class)
    ResponseEntity<?> unavailable(RegistryUnavailableException e) {
        log.warn("agent registry unavailable for admin request: {}",
                e.getCause() != null ? e.getCause().toString() : e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "registry_unavailable"));
    }

    private static String validate(String field, String value, int max) {
        if (value == null || value.isBlank()) return field + " must not be blank";
        if (value.length() > max) return field + " must be at most " + max + " characters";
        return null;
    }

    private static ResponseEntity<?> notFound() {
        return error(HttpStatus.NOT_FOUND, "agent_not_found", "no such agent");
    }

    private static ResponseEntity<?> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", message));
    }
}
