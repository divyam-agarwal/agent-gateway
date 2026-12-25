package dev.agentgateway.identity;

import static dev.agentgateway.testsupport.TestIdentity.RESOURCE_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.agentgateway.identity.IdentityProperties.Tenant;
import dev.agentgateway.testsupport.TestIdentity;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;

class TokenValidationTest {
    private final TenantJwtDecoders decoders =
            new TenantJwtDecoders(new IdentityProperties(RESOURCE_ID, List.of(TestIdentity.tenant("acme"), TestIdentity.tenant("globex")), null));

    private CallerAuthentication authenticate(String token) {
        return authenticate(decoders, TestIdentity.issuer("acme"), token);
    }

    private static CallerAuthentication authenticate(TenantJwtDecoders decoders, String issuer, String token) {
        AuthenticationManager manager = decoders.resolve(issuer);
        assertThat(manager).as("manager for " + issuer).isNotNull();
        Authentication result = manager.authenticate(new BearerTokenAuthenticationToken(token));
        assertThat(result).isInstanceOf(CallerAuthentication.class);
        return (CallerAuthentication) result;
    }

    private void assertRejected(String token, String reason) {
        assertThatThrownBy(() -> authenticate(token))
                .isInstanceOf(InvalidBearerTokenException.class)
                .hasMessageContaining(reason)
                .satisfies(e -> assertThat(((InvalidBearerTokenException) e).getError().getErrorCode()).isEqualTo("invalid_token"));
    }

    private static TestIdentity.TokenBuilder acme() {
        return TestIdentity.builder("acme", "alice", "coding-agent");
    }

    @Test void validTokenYieldsCallerIdentity() {
        String token = TestIdentity.token("acme", "alice", "coding-agent");
        CallerAuthentication auth = authenticate(token);
        assertThat(auth.caller()).isEqualTo(new CallerIdentity("acme", "alice", "coding-agent"));
        assertThat(auth.getPrincipal()).isEqualTo(auth.caller());
        assertThat(auth.isAuthenticated()).isTrue();
        assertThat(auth.getCredentials()).as("the token is not retained").isNull();
        assertThat(auth.toString()).doesNotContain(token.substring(token.lastIndexOf('.') + 1));
    }

    @Test void secondTenantResolvesToItsOwnIdentity() {
        CallerAuthentication auth = authenticate(decoders, TestIdentity.issuer("globex"), TestIdentity.token("globex", "carol", "coding-agent"));
        assertThat(auth.caller()).isEqualTo(new CallerIdentity("globex", "carol", "coding-agent"));
    }

    @Test void audienceAsSingleStringIsAccepted() {
        CallerAuthentication auth = authenticate(acme().claim("aud", RESOURCE_ID.toString()).build());
        assertThat(auth.caller().tenantId()).isEqualTo("acme");
    }

    @Test void audienceArrayWithOtherEntriesIsAccepted() {
        authenticate(acme().claim("aud", List.of("account", RESOURCE_ID.toString())).build());
    }

    @Test void unknownIssuerResolvesToNull() {
        assertThat(decoders.resolve("https://evil.example/realms/acme")).isNull();
        assertThat(decoders.resolve(TestIdentity.issuer("acme") + "/")).as("exact match only").isNull();
        assertThat(decoders.resolve(null)).isNull();
    }

    @Test void issuerClaimMustMatchTheResolvedTenant() {
        // Defence in depth: even if a caller resolved acme's manager, a token naming another issuer fails.
        assertRejected(acme().claim("iss", TestIdentity.issuer("globex")).build(), "iss");
    }

    @Test void wrongAudienceIsRejected() {
        assertRejected(acme().claim("aud", List.of("account", "https://other.invalid/mcp")).build(), "aud");
        assertRejected(acme().without("aud").build(), "aud");
    }

    @Test void expiredTokenIsRejected() {
        assertRejected(acme().claim("exp", Instant.now().minusSeconds(31)).claim("iat", Instant.now().minusSeconds(300)).build(), "expired");
    }

    @Test void expiryWithinSkewIsAccepted() {
        authenticate(acme().claim("exp", Instant.now().minusSeconds(20)).claim("iat", Instant.now().minusSeconds(300)).build());
    }

    @Test void missingExpIsRejected() {
        assertRejected(acme().without("exp").build(), "exp");
    }

    @Test void missingIatIsRejected() {
        // Short exp: Spring would otherwise invent iat = exp - 1s, which is within the skew of now.
        assertRejected(acme().without("iat").claim("exp", Instant.now().plusSeconds(10)).build(), "iat is required");
    }

    @Test void iatInTheFutureBeyondSkewIsRejected() {
        assertRejected(acme().claim("iat", Instant.now().plusSeconds(120)).build(), "iat is in the future");
    }

    @Test void idTokenTypIsRejected() {
        assertRejected(acme().claim("typ", "ID").build(), "typ");
        assertRejected(acme().claim("typ", "Refresh").build(), "typ");
        assertRejected(acme().without("typ").build(), "typ");
    }

    @Test void missingAzpIsRejected() {
        assertRejected(acme().without("azp").build(), "azp");
        assertRejected(acme().claim("azp", "  ").build(), "azp");
    }

    @Test void missingSubIsRejected() {
        assertRejected(acme().without("sub").build(), "sub");
    }

    @Test void hs256AndNoneAreRejected() {
        assertThatThrownBy(() -> authenticate(acme().alg("HS256").build())).isInstanceOf(InvalidBearerTokenException.class);
        assertThatThrownBy(() -> authenticate(acme().alg("none").build())).isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test void otherRsaAlgorithmIsRejected() {
        assertThatThrownBy(() -> authenticate(acme().alg("RS512").build())).isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test void signatureFromOtherKeyIsRejected() {
        // Forged with a key nobody publishes, but claiming acme's key id.
        String forged = acme().signingKey(TestIdentity.strayKey()).kid(TestIdentity.keyOf("acme").getKeyID()).build();
        assertThatThrownBy(() -> authenticate(forged)).isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test void tokenFromTenantAValidatedAgainstTenantBKeysFails() {
        // Claims acme's issuer but is signed with globex's (genuine, published) key.
        String crossTenant = acme().signingKey(TestIdentity.keyOf("globex")).build();
        assertThatThrownBy(() -> authenticate(crossTenant)).isInstanceOf(InvalidBearerTokenException.class);
    }

    /** Random kids force refetches (key rotation); they must not turn the gateway into a JWKS flooder. */
    @Test void unknownKidRefetchesAreRateLimited() {
        TenantJwtDecoders fresh = new TenantJwtDecoders(new IdentityProperties(RESOURCE_ID, List.of(TestIdentity.tenant("ratelimit")), null));
        String issuer = TestIdentity.issuer("ratelimit");
        int before = TestIdentity.jwksRequests("ratelimit");
        authenticate(fresh, issuer, TestIdentity.token("ratelimit", "alice", "coding-agent"));
        for (int i = 0; i < 20; i++) {
            String randomKid = TestIdentity.builder("ratelimit", "alice", "coding-agent").kid("kid-" + UUID.randomUUID()).build();
            assertThatThrownBy(() -> authenticate(fresh, issuer, randomKid)).isInstanceOf(InvalidBearerTokenException.class);
        }
        assertThat(TestIdentity.jwksRequests("ratelimit") - before).isBetween(1, 2);
        // Cached keys keep serving genuine tokens while refetches are being refused.
        authenticate(fresh, issuer, TestIdentity.token("ratelimit", "bob", "coding-agent"));
    }

    @Test void realmRolesAreExtracted() {
        CallerAuthentication auth = authenticate(acme().roles("gateway-admin").build());
        assertThat(auth.realmRoles()).containsExactly("gateway-admin");
    }

    @Test void noRealmAccessMeansNoRoles() {
        assertThat(authenticate(acme().without("realm_access").build()).realmRoles()).isEmpty();
    }

    @Test void tenantConfigIsValidatedAtStartup() {
        assertThatThrownBy(() -> new IdentityProperties(RESOURCE_ID, List.of(TestIdentity.tenant("acme"), TestIdentity.tenant("acme")), null))
                .hasMessageContaining("duplicate tenant id");
        Tenant sameIssuer = new Tenant("acme2", TestIdentity.issuer("acme"), TestIdentity.jwksUri("acme"));
        assertThatThrownBy(() -> new IdentityProperties(RESOURCE_ID, List.of(TestIdentity.tenant("acme"), sameIssuer), null))
                .hasMessageContaining("duplicate tenant issuer");
        assertThatThrownBy(() -> new Tenant("Acme.Corp", "https://x.invalid", URI.create("https://x.invalid/jwks")))
                .hasMessageContaining("must match");
        assertThatThrownBy(() -> new Tenant("acme", " ", URI.create("https://x.invalid/jwks"))).hasMessageContaining("issuer");
        assertThatThrownBy(() -> new Tenant("acme", "https://x.invalid", null)).hasMessageContaining("jwks-uri");
        assertThatThrownBy(() -> new IdentityProperties(null, List.of(), null)).hasMessageContaining("resource-id");
        assertThat(new IdentityProperties(RESOURCE_ID, null, null).tenants()).isEmpty();
        // Admin clients: default gateway-admin-cli; blank entries are configuration errors.
        assertThat(new IdentityProperties(RESOURCE_ID, null, null).adminClients()).containsExactly("gateway-admin-cli");
        assertThat(new IdentityProperties(RESOURCE_ID, null, List.of()).adminClients()).isEmpty();
        assertThatThrownBy(() -> new IdentityProperties(RESOURCE_ID, null, List.of(" ")))
                .hasMessageContaining("admin-clients");
        assertThatThrownBy(() -> new IdentityProperties(RESOURCE_ID, null, java.util.Arrays.asList("ok", null)))
                .hasMessageContaining("admin-clients");
    }

    /** Review Focus 1: an unreachable JWKS neither breaks startup nor other tenants, and recovers. */
    @Test void jwksDownAtCreationDoesNotThrowAndRejectsUntilReachable() throws IOException {
        int port;
        try (ServerSocket reserved = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            port = reserved.getLocalPort();
        }
        Tenant down = new Tenant("down", TestIdentity.issuer("down"), URI.create("http://127.0.0.1:" + port + "/jwks/down"));
        TenantJwtDecoders withDown = new TenantJwtDecoders(new IdentityProperties(RESOURCE_ID, List.of(down, TestIdentity.tenant("acme")), null));
        String token = TestIdentity.token("down", "dave", "coding-agent");

        assertThatThrownBy(() -> authenticate(withDown, down.issuer(), token)).isInstanceOf(InvalidBearerTokenException.class);
        assertThat(authenticate(withDown, TestIdentity.issuer("acme"), TestIdentity.token("acme", "alice", "coding-agent")).caller().tenantId())
                .isEqualTo("acme");

        HttpServer jwks = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        jwks.createContext("/jwks/down", exchange -> {
            byte[] body = TestIdentity.jwksJson("down").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        jwks.start();
        try {
            assertThat(authenticate(withDown, down.issuer(), token).caller()).isEqualTo(new CallerIdentity("down", "dave", "coding-agent"));
        } finally {
            jwks.stop(0);
        }
    }
}
