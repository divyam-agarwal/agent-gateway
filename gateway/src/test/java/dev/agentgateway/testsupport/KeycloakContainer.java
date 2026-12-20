package dev.agentgateway.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keycloak 26.8.3 in dev mode importing the committed demo realms ({@code deploy/keycloak/*-realm.json}),
 * so tests exercise the realm configuration itself (audience mapper, {@code typ}, {@code azp}, role claim).
 *
 * <p>No {@code KC_HOSTNAME}: the mapped port is unknown before start, and in dev mode
 * ({@code hostname-strict=false}) Keycloak derives {@code iss} from the request URL. Tokens are therefore
 * fetched through {@link #baseUrl()}, and tests configure each tenant's {@code issuer} and {@code jwks-uri}
 * from that same URL ({@link #issuer}, {@link #jwksUri}).
 */
public final class KeycloakContainer extends GenericContainer<KeycloakContainer> {
    public static final String IMAGE = "keycloak/keycloak:26.8.3";
    private static final Path REALMS = Path.of("..", "deploy", "keycloak").toAbsolutePath().normalize();
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    public KeycloakContainer() {
        super(DockerImageName.parse(IMAGE));
        withCommand("start-dev", "--import-realm");
        withExposedPorts(8080);
        for (String realm : new String[] {"acme", "globex"}) {
            withCopyFileToContainer(MountableFile.forHostPath(REALMS.resolve(realm + "-realm.json")),
                    "/opt/keycloak/data/import/" + realm + "-realm.json");
        }
        // Both realms are imported before the HTTP listener opens; /realms/globex answering means both exist.
        waitingFor(Wait.forHttp("/realms/globex").forPort(8080).forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(3)));
    }

    /** The container's URL as seen from the test JVM, e.g. {@code http://localhost:32771}. */
    public String baseUrl() {
        return "http://" + getHost() + ":" + getMappedPort(8080);
    }

    public String issuer(String realm) {
        return baseUrl() + "/realms/" + realm;
    }

    public String jwksUri(String realm) {
        return issuer(realm) + "/protocol/openid-connect/certs";
    }

    /**
     * Resource Owner Password grant against the realm's token endpoint (enabled on the demo clients only,
     * ADR-0005). {@code clientSecret} is null for public clients; {@code scope} may be null.
     * Returns the token endpoint's JSON response ({@code access_token}, and {@code id_token} when
     * {@code scope} includes {@code openid}).
     */
    public JsonNode passwordGrant(String realm, String clientId, String clientSecret, String username,
            String password, String scope) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "password");
        form.put("client_id", clientId);
        if (clientSecret != null) form.put("client_secret", clientSecret);
        form.put("username", username);
        form.put("password", password);
        if (scope != null) form.put("scope", scope);
        String body = form.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(URI.create(issuer(realm) + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("token request for " + username + "@" + realm + " via " + clientId
                        + " failed: HTTP " + response.statusCode() + " " + response.body());
            }
            return MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
