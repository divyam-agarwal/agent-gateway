package dev.agentgateway.registry;

import static dev.agentgateway.jsonrpc.GatewayErrors.AGENT_NOT_AUTHORIZED;
import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_UNAVAILABLE;

import dev.agentgateway.identity.CallerAuthentication;
import dev.agentgateway.identity.CallerIdentity;
import dev.agentgateway.jsonrpc.GatewayErrors;
import dev.agentgateway.jsonrpc.JsonRpcCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The agent check on every request of the API chain except {@code /admin/**}, right after the bearer
 * token is validated: the caller's (tenant, {@code azp}) must be a registered agent with status
 * ACTIVE, read from the registry on every request (no cache, so a revocation applies to the very next request).
 *
 * <ul>
 *   <li>Absent or REVOKED ⇒ 403 with JSON-RPC error {@code -32005} "Agent not authorized" (no
 *       {@code WWW-Authenticate}: the token is fine; the agent is not allowed). Logged at INFO.
 *   <li>Registry failure ⇒ 503 with {@code -32001} "Agent registry unavailable", logged at WARN:
 *       an outage is never read as "allowed".
 *   <li>No authentication yet ⇒ passed on unchanged: the chain's authorization rule (later in the
 *       chain) answers it with the 401 challenge. Any other kind of authentication is refused (403).
 * </ul>
 *
 * <p>The scope is a deny-list on purpose: everything is checked unless it is {@code /admin/**}, which
 * has its own rule (admin role and admin client, {@code SecurityConfig}) because an admin is a user of
 * an admin client, not an agent. A handler mapped later outside {@code /mcp} is therefore checked
 * without anyone remembering to add it here, and an unregistered agent probing unknown paths gets 403,
 * not 404.
 *
 * <p>Runs on the async re-dispatch too (the SSE {@code GET /mcp} is re-dispatched when its stream
 * ends), so no request or async dispatch is served without the check. A refusal never writes into a
 * response that is already committed (e.g. an event stream that has started): it is logged and the
 * request goes no further.
 */
public class AgentAuthorizationFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(AgentAuthorizationFilter.class);
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    /** The only paths not checked here; {@code SecurityConfig} authorizes them separately. */
    public static final String ADMIN_PATHS = "/admin/**";
    private static final RequestMatcher ADMIN = PathPatternRequestMatcher.withDefaults().matcher(ADMIN_PATHS);

    private final AgentRegistry registry;
    private final JsonRpcCodec codec = new JsonRpcCodec();

    public AgentAuthorizationFilter(AgentRegistry registry) {
        this.registry = registry;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return ADMIN.matches(request);
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            chain.doFilter(request, response);
            return;
        }
        if (!(authentication instanceof CallerAuthentication caller)) {
            log.warn("agent not authorized: unexpected authentication type {}", authentication.getClass().getName());
            refuse(response, HttpServletResponse.SC_FORBIDDEN, AGENT_NOT_AUTHORIZED, "Agent not authorized");
            return;
        }
        CallerIdentity identity = caller.caller();
        Optional<Agent> agent;
        try {
            agent = registry.find(identity.tenantId(), identity.agentClientId());
        } catch (RegistryUnavailableException e) {
            // The cause, not the stack trace: during an outage this fires on every request.
            log.warn("agent registry unavailable, refusing {} {} for {}: {}", request.getMethod(),
                    CONTROL.matcher(request.getRequestURI()).replaceAll("?"), loggable(identity),
                    e.getCause() != null ? e.getCause().toString() : e.getMessage());
            refuse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, DOWNSTREAM_UNAVAILABLE,
                    "Agent registry unavailable");
            return;
        }
        if (agent.isEmpty() || agent.get().status() != AgentStatus.ACTIVE) {
            log.info("agent not authorized: {} ({})", loggable(identity),
                    agent.map(a -> a.status().name()).orElse("not registered"));
            refuse(response, HttpServletResponse.SC_FORBIDDEN, AGENT_NOT_AUTHORIZED, "Agent not authorized");
            return;
        }
        chain.doFilter(request, response);
    }

    private void refuse(HttpServletResponse response, int status, int code, String message) throws IOException {
        if (response.isCommitted()) {
            log.warn("refusal ({} {}) not written: response already committed", status, code);
            return;
        }
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(codec.write(GatewayErrors.error(null, code, message)));
    }

    /** Claims come from a validated token, but are still kept from forging log lines. */
    private static String loggable(CallerIdentity identity) {
        return CONTROL.matcher(identity.toString()).replaceAll("?");
    }
}
