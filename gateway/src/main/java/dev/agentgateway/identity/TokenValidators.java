package dev.agentgateway.identity;

import dev.agentgateway.identity.IdentityProperties.Tenant;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;

/**
 * The claim checks every access token must pass, per tenant (signature and algorithm are checked
 * by the decoder before these run). Each failure is an {@code invalid_token} error with a short
 * reason that never quotes the token.
 *
 * <ul>
 *   <li>{@code iss} equals the tenant's issuer exactly (defence in depth: the issuer already chose
 *       this tenant's keys).
 *   <li>{@code exp} and {@code iat} required, 30 s clock skew. Spring's {@code JwtIssuedAtValidator}
 *       is not used: it rejects any {@code iat} older than the skew, i.e. every token after 30 s.
 *   <li>{@code aud} contains {@code gateway.resource-id} (RFC 8707 audience binding): a token minted
 *       for another service cannot be replayed here.
 *   <li>{@code typ} is {@code Bearer}: Keycloak's mark of an access token, so ID and refresh tokens
 *       from the same realm and keys are refused.
 *   <li>{@code azp} (the agent) and {@code sub} (the user) present and non-blank: without them the
 *       caller cannot be identified, so the token is useless and refused rather than half-trusted.
 * </ul>
 */
public final class TokenValidators {
    public static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private TokenValidators() {}

    public static OAuth2TokenValidator<Jwt> forTenant(Tenant tenant, URI resourceId) {
        String issuer = tenant.issuer();
        String audience = resourceId.toString();
        JwtTimestampValidator timestamps = new JwtTimestampValidator(CLOCK_SKEW);
        timestamps.setAllowEmptyExpiryClaim(false);
        return new DelegatingOAuth2TokenValidator<>(List.of(
                check("iss is not this tenant's issuer", jwt -> issuer.equals(jwt.getClaimAsString("iss"))),
                timestamps,
                check("iat is required", jwt -> jwt.getIssuedAt() != null),
                check("iat is in the future", jwt -> jwt.getIssuedAt() == null
                        || !jwt.getIssuedAt().isAfter(Instant.now().plus(CLOCK_SKEW))),
                check("aud does not include this resource", jwt -> {
                    List<String> aud = jwt.getAudience();
                    return aud != null && aud.contains(audience);
                }),
                check("typ is not Bearer (not an access token)", jwt -> "Bearer".equals(jwt.getClaimAsString("typ"))),
                check("azp is required", jwt -> nonBlank(jwt.getClaimAsString("azp"))),
                check("sub is required", jwt -> nonBlank(jwt.getSubject()))));
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** {@link DelegatingOAuth2TokenValidator} runs every check, so each must tolerate missing claims. */
    private static OAuth2TokenValidator<Jwt> check(String reason, Predicate<Jwt> test) {
        OAuth2Error error = new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, reason, null);
        return jwt -> test.test(jwt) ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(error);
    }
}
