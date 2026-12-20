package dev.agentgateway.testsupport;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import dev.agentgateway.identity.IdentityProperties.Tenant;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Test identity provider: one RSA signing key per tenant (as each Keycloak realm has its own keys),
 * published by a JDK {@link HttpServer} on a random loopback port at {@code /jwks/<tenantId>}, and a
 * builder for access tokens shaped like Keycloak's. {@link #token} gives a token every check accepts;
 * {@link #builder} lets a test break exactly one thing.
 */
public final class TestIdentity {
    /** The gateway's resource identifier in tests; valid tokens carry it in {@code aud}. */
    public static final URI RESOURCE_ID = URI.create("https://gateway.test.invalid/mcp");

    private static final Map<String, RSAKey> KEYS = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> JWKS_REQUESTS = new ConcurrentHashMap<>();
    private static final HttpServer JWKS_SERVER = startJwksServer();

    private TestIdentity() {}

    public static String issuer(String tenantId) {
        return "https://test.invalid/realms/" + tenantId;
    }

    public static URI jwksUri(String tenantId) {
        return URI.create("http://127.0.0.1:" + JWKS_SERVER.getAddress().getPort() + "/jwks/" + tenantId);
    }

    public static Tenant tenant(String id) {
        return new Tenant(id, issuer(id), jwksUri(id));
    }

    /** The tenant's signing key (private part included); created on first use. */
    public static RSAKey keyOf(String tenantId) {
        return KEYS.computeIfAbsent(tenantId, TestIdentity::generateKey);
    }

    /** A fresh key published by no JWKS, for forged-signature tests. */
    public static RSAKey strayKey() {
        return generateKey("stray");
    }

    /** How many times the JWKS endpoint has served this tenant's key set. */
    public static int jwksRequests(String tenantId) {
        return JWKS_REQUESTS.computeIfAbsent(tenantId, t -> new AtomicInteger()).get();
    }

    /** The public JWK Set document for a tenant, as the JWKS endpoint serves it. */
    public static String jwksJson(String tenantId) {
        return new JWKSet(keyOf(tenantId).toPublicJWK()).toString();
    }

    /** A token every validation check accepts, for {@link #RESOURCE_ID}. */
    public static String token(String tenantId, String sub, String azp) {
        return builder(tenantId, sub, azp).build();
    }

    public static TokenBuilder builder(String tenantId, String sub, String azp) {
        return new TokenBuilder(tenantId, sub, azp);
    }

    /** Sets {@code gateway.resource-id} and {@code gateway.tenants[*]} for a Spring test. */
    public static void register(DynamicPropertyRegistry r, String... tenantIds) {
        r.add("gateway.resource-id", RESOURCE_ID::toString);
        for (int i = 0; i < tenantIds.length; i++) {
            String id = tenantIds[i];
            String prefix = "gateway.tenants[" + i + "].";
            r.add(prefix + "id", () -> id);
            r.add(prefix + "issuer", () -> issuer(id));
            r.add(prefix + "jwks-uri", () -> jwksUri(id).toString());
        }
    }

    /**
     * Builds a Keycloak-shaped access token: header {@code alg=RS256, kid=<tenant key>}; claims
     * {@code iss, sub, azp, aud=[resource id], typ=Bearer, iat=now, exp=now+5m,
     * realm_access.roles=[]}. Every claim and the algorithm and key can be overridden.
     */
    public static final class TokenBuilder {
        private final Map<String, Object> claims = new LinkedHashMap<>();
        private String algorithm = JWSAlgorithm.RS256.getName();
        private RSAKey signingKey;
        private String kid;

        private TokenBuilder(String tenantId, String sub, String azp) {
            Instant now = Instant.now();
            signingKey = keyOf(tenantId);
            kid = signingKey.getKeyID();
            claims.put("iss", issuer(tenantId));
            claims.put("sub", sub);
            claims.put("azp", azp);
            claims.put("aud", List.of(RESOURCE_ID.toString()));
            claims.put("typ", "Bearer");
            claims.put("iat", now.getEpochSecond());
            claims.put("exp", now.plusSeconds(300).getEpochSecond());
            claims.put("realm_access", Map.of("roles", List.of()));
        }

        /** Sets a claim; {@code exp}, {@code iat} and {@code nbf} take an {@link Instant}. */
        public TokenBuilder claim(String name, Object value) {
            claims.put(name, value instanceof Instant t ? t.getEpochSecond() : value);
            return this;
        }

        public TokenBuilder without(String claim) {
            claims.remove(claim);
            return this;
        }

        public TokenBuilder roles(String... roles) {
            return claim("realm_access", Map.of("roles", List.of(roles)));
        }

        /** {@code RS256}, {@code RS512}, {@code HS256} (signed with a random secret) or {@code none}. */
        public TokenBuilder alg(String algorithm) {
            this.algorithm = algorithm;
            return this;
        }

        /** Signs with this key, advertising its own {@code kid}. */
        public TokenBuilder signingKey(RSAKey key) {
            this.signingKey = key;
            this.kid = key.getKeyID();
            return this;
        }

        public TokenBuilder kid(String kid) {
            this.kid = kid;
            return this;
        }

        public String build() {
            JWTClaimsSet.Builder set = new JWTClaimsSet.Builder();
            claims.forEach(set::claim);
            JWTClaimsSet claimSet = set.build();
            try {
                if (algorithm.equals("none")) {
                    return new PlainJWT(claimSet).serialize();
                }
                JWSAlgorithm alg = JWSAlgorithm.parse(algorithm);
                SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(alg).keyID(kid).build(), claimSet);
                if (JWSAlgorithm.Family.HMAC_SHA.contains(alg)) {
                    byte[] secret = new byte[64];
                    new SecureRandom().nextBytes(secret);
                    jwt.sign(new MACSigner(secret));
                } else {
                    jwt.sign(new RSASSASigner(signingKey));
                }
                return jwt.serialize();
            } catch (JOSEException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static RSAKey generateKey(String name) {
        try {
            return new RSAKeyGenerator(2048).keyID(name + "-key").generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer startJwksServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/jwks/", exchange -> {
                String tenantId = exchange.getRequestURI().getPath().substring("/jwks/".length());
                JWKS_REQUESTS.computeIfAbsent(tenantId, t -> new AtomicInteger()).incrementAndGet();
                byte[] body = jwksJson(tenantId).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.setExecutor(null);
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
