package dev.agentgateway.identity;

import dev.agentgateway.registry.AgentAuthorizationFilter;
import dev.agentgateway.registry.AgentRegistry;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorityAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationManagers;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerAuthenticationManagerResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

/**
 * Who may reach what. Two filter chains, both stateless (no HTTP session, no cookies) and both
 * deny-by-default for every dispatcher type (Spring Security 7 authorizes ASYNC and ERROR dispatches
 * too, so the SSE {@code GET /mcp} and streamed {@code POST} responses stay behind the same rule):
 *
 * <ol>
 *   <li><b>Public</b> ({@code /.well-known/**} and {@code /actuator/health}): exactly
 *       {@code GET /actuator/health} and {@code GET /.well-known/oauth-protected-resource/mcp} are
 *       open; anything else under these prefixes gets the 401 challenge. This chain has no
 *       resource-server support on purpose: Spring Security 7's resource-server configurer always
 *       installs its own RFC 9728 filter, which answers every
 *       {@code /.well-known/oauth-protected-resource/**} path with a {@code resource} derived from the
 *       request's Host header. Keeping {@code /.well-known/**} out of the API chain means that filter
 *       never sees a request; {@link ResourceMetadataController} serves the document from
 *       configuration instead.
 *   <li><b>API</b> (everything else: {@code /mcp}, {@code /admin/**}, unmapped paths, the error
 *       page): a valid bearer token from one of the configured tenants. {@code /admin/**} also needs
 *       realm role {@code gateway-admin} <em>and</em> a token issued to one of
 *       {@code gateway.admin-clients} ({@code azp}; default {@code gateway-admin-cli}), else 403:
 *       Keycloak copies a user's realm roles into tokens for every client, so the role alone would
 *       let an agent acting for an admin administer agents, itself included (ADR-0006). Tokens are
 *       read from the {@code Authorization} header only ({@link DefaultBearerTokenResolver} defaults: no query or
 *       form parameter), so they do not end up in access logs, proxies or browser history. The
 *       token's {@code iss} picks the tenant via {@link TenantJwtDecoders}; an issuer outside the
 *       allow-list is refused without any network call.
 * </ol>
 *
 * <p>CSRF protection is off: it defends cookie- or session-authenticated browsers, and this
 * application has neither (bearer tokens only, never sent automatically by a browser), so it would
 * only turn some 401s into 403s. Every refusal goes through {@link BearerChallengeEntryPoint}.
 *
 * <p>In the API chain, {@link AgentAuthorizationFilter} runs right after bearer authentication on
 * every request except {@code /admin/**} (every dispatch, async included): a valid token is not
 * enough, its agent must be registered and ACTIVE in the token's tenant. There is no default
 * {@link AgentRegistry}: without one this configuration cannot be built and the application does not
 * start.
 */
@Configuration
@EnableConfigurationProperties(IdentityProperties.class)
public class SecurityConfig {
    static final String METADATA_PATH = "/.well-known/oauth-protected-resource/mcp";
    /** Keycloak realm role (from {@code realm_access.roles}) that may use {@code /admin/**}. */
    static final String ADMIN_ROLE = "gateway-admin";
    static final String HEALTH_PATH = "/actuator/health";

    @Bean
    @Order(1)
    SecurityFilterChain publicEndpoints(HttpSecurity http, BearerChallengeEntryPoint challenge) throws Exception {
        return http
                .securityMatcher("/.well-known/**", HEALTH_PATH)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, METADATA_PATH, HEALTH_PATH).permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint(challenge))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain api(HttpSecurity http, TenantJwtDecoders tenants, BearerChallengeEntryPoint challenge,
            AgentRegistry agents, IdentityProperties identity) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth
                        // The role carries no tenant; AdminAgentsController scopes every call to the
                        // caller's own tenant. AgentAuthorizationFilter does not run here: an admin is
                        // a user of an admin client, not an agent.
                        .requestMatchers(AgentAuthorizationFilter.ADMIN_PATHS).access(admin(identity.adminClients()))
                        .anyRequest().authenticated())
                .oauth2ResourceServer(rs -> rs
                        .authenticationManagerResolver(new JwtIssuerAuthenticationManagerResolver(tenants))
                        .bearerTokenResolver(new DefaultBearerTokenResolver())
                        .authenticationEntryPoint(challenge))
                // Not a bean: a Filter bean would also be registered with the servlet container and
                // run outside the security chain.
                .addFilterAfter(new AgentAuthorizationFilter(agents), BearerTokenAuthenticationFilter.class)
                .exceptionHandling(e -> e.authenticationEntryPoint(challenge))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .build();
    }

    /** Role {@value #ADMIN_ROLE} and {@code azp} in {@code adminClients}; anything else is denied (403). */
    static AuthorizationManager<RequestAuthorizationContext> admin(List<String> adminClients) {
        Set<String> clients = Set.copyOf(adminClients);
        AuthorizationManager<RequestAuthorizationContext> adminClient = (authentication, context) ->
                new AuthorizationDecision(authentication.get() instanceof CallerAuthentication caller
                        && clients.contains(caller.caller().agentClientId()));
        return AuthorizationManagers.allOf(AuthorityAuthorizationManager.hasRole(ADMIN_ROLE), adminClient);
    }
}
