package dev.agentgateway.identity;

import dev.agentgateway.identity.IdentityProperties.Tenant;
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
 * not stop startup or affect other tenants; its tokens are refused until the keys load. Key
 * fetches use Spring Security's default HTTP client, which times out after 30 s (connect and read),
 * so a hung JWKS endpoint delays that tenant's requests but cannot block them forever.
 */
@Component
public final class TenantJwtDecoders implements AuthenticationManagerResolver<String> {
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
        NimbusJwtDecoder nimbus = NimbusJwtDecoder.withJwkSetUri(tenant.jwksUri().toString())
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
                // Keys could not be fetched. Refuse the token as invalid (401) rather than let it
                // surface as a server error: fail closed, and the agent may retry later.
                throw new BadJwtException("signing keys for tenant " + tenant.id() + " are unavailable", e);
            }
        };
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
