package dev.agentgateway.identity;

import dev.agentgateway.identity.IdentityProperties.Tenant;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.stereotype.Component;

/**
 * Issuer allow-list: maps a token's {@code iss} to the {@link AuthenticationManager} of the one
 * configured tenant with exactly that issuer, or {@code null} for any other issuer (Spring's
 * {@code JwtIssuerAuthenticationManagerResolver} then refuses the token with 401). Nothing is ever
 * discovered from the token: keys come only from the tenant's configured {@code jwks-uri}.
 *
 * <p>Each tenant's decoder is built once, here, and fetches its JWK Set lazily on first use (then
 * caches it; an unknown {@code kid} triggers a refetch). A tenant whose JWKS endpoint is down does
 * not stop startup or affect other tenants; its tokens are refused until the keys load (subject to
 * the refetch rate limit, see {@link #jwkSource}).
 */
@Component
public final class TenantJwtDecoders implements AuthenticationManagerResolver<String> {
    static final long JWKS_CACHE_TTL_MS = 5 * 60 * 1000L;
    static final long JWKS_MIN_REFETCH_MS = 30_000L;
    static final int JWKS_HTTP_TIMEOUT_MS = 5_000;
    static final int JWKS_MAX_BYTES = 256 * 1024;

    private final Map<String, AuthenticationManager> byIssuer;

    public TenantJwtDecoders(IdentityProperties properties) {
        Map<String, AuthenticationManager> managers = new LinkedHashMap<>();
        for (Tenant tenant : properties.tenants()) {
            managers.put(tenant.issuer(), manager(tenant, decoder(tenant, properties)));
        }
        this.byIssuer = Map.copyOf(managers);
    }

    @Override
    public AuthenticationManager resolve(String issuer) {
        return issuer == null ? null : byIssuer.get(issuer);
    }

    private static JwtDecoder decoder(Tenant tenant, IdentityProperties properties) {
        NimbusJwtDecoder nimbus = NimbusJwtDecoder.withJwkSource(jwkSource(tenant))
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .build();
        nimbus.setJwtValidator(TokenValidators.forTenant(tenant, properties.resourceId()));
        nimbus.setClaimSetConverter(claimsKeepingMissingIat());
        return token -> {
            try {
                return nimbus.decode(token);
            } catch (BadJwtException e) {
                throw e;
            } catch (JwtException e) {
                // Anything else Nimbus could not get through: keys could not be fetched (endpoint down,
                // or refetch rate-limited), or JOSE processing failed. Refuse the token as invalid (401)
                // rather than let it surface as a server error: fail closed, and the agent may retry
                // later. The message stays neutral because the cause varies; the cause is kept.
                throw new BadJwtException("token could not be verified for tenant " + tenant.id(), e);
            }
        };
    }

    /**
     * The tenant's keys, fetched from its configured {@code jwks-uri} only, lazily, and cached for
     * {@link #JWKS_CACHE_TTL_MS}. A token with an unknown {@code kid} forces a refetch (key
     * rotation), so refetches are rate-limited: at most two fetches per {@link #JWKS_MIN_REFETCH_MS}
     * per tenant. Without the limit, anyone could send tokens with random {@code kid}s and make the
     * gateway hit Keycloak on every request. (Spring's {@code withJwkSetUri} builder turns Nimbus's
     * rate limiting off, hence this source is built here.) Fetches time out after
     * {@link #JWKS_HTTP_TIMEOUT_MS} and bodies are capped at {@link #JWKS_MAX_BYTES}.
     */
    private static JWKSource<SecurityContext> jwkSource(Tenant tenant) {
        URL url;
        try {
            url = tenant.jwksUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("tenant " + tenant.id() + ": jwks-uri is not a URL", e);
        }
        return JWKSourceBuilder.<SecurityContext>create(url,
                        new DefaultResourceRetriever(JWKS_HTTP_TIMEOUT_MS, JWKS_HTTP_TIMEOUT_MS, JWKS_MAX_BYTES))
                .cache(JWKS_CACHE_TTL_MS, JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT)
                .refreshAheadCache(false)
                .rateLimited(JWKS_MIN_REFETCH_MS)
                .build();
    }

    /**
     * Spring's default claim conversion invents {@code iat = exp - 1s} when {@code iat} is absent,
     * which would let the "iat is required" check pass for tokens that have none. Undo that one
     * default; every other conversion (e.g. a single-string {@code aud} to a list) is kept.
     */
    private static Converter<Map<String, Object>, Map<String, Object>> claimsKeepingMissingIat() {
        MappedJwtClaimSetConverter defaults = MappedJwtClaimSetConverter.withDefaults(Map.of());
        return claims -> {
            Map<String, Object> converted = new HashMap<>(defaults.convert(claims));
            if (claims.get(JwtClaimNames.IAT) == null) {
                converted.remove(JwtClaimNames.IAT);
            }
            return converted;
        };
    }

    private static AuthenticationManager manager(Tenant tenant, JwtDecoder decoder) {
        JwtAuthenticationProvider provider = new JwtAuthenticationProvider(decoder);
        provider.setJwtAuthenticationConverter(jwt -> new CallerAuthentication(
                new CallerIdentity(tenant.id(), jwt.getSubject(), jwt.getClaimAsString("azp")), realmRoles(jwt)));
        return provider::authenticate;
    }

    private static List<String> realmRoles(Jwt jwt) {
        Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
        if (realmAccess == null || !(realmAccess.get("roles") instanceof Collection<?> roles)) {
            return List.of();
        }
        return roles.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }
}
