package dev.agentgateway.identity;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * OAuth 2.0 Protected Resource Metadata (RFC 9728) for {@code /mcp}, at the path-suffixed well-known
 * URL that the 401 challenge names. Built once from configuration: {@code resource} is
 * {@code gateway.resource-id} (what tokens must carry in {@code aud}), {@code authorization_servers}
 * lists every tenant's issuer in configuration order (one endpoint serves all tenants; an agent is
 * expected to know its realm), and tokens are accepted in the header only. No {@code scopes_supported}:
 * nothing is scope-gated in M2. Public and cacheable for five minutes; it holds nothing secret.
 */
@RestController
public class ResourceMetadataController {
    static final Duration MAX_AGE = Duration.ofMinutes(5);

    private final Map<String, Object> document;

    public ResourceMetadataController(IdentityProperties properties) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("resource", properties.resourceId().toString());
        doc.put("authorization_servers", properties.tenants().stream().map(IdentityProperties.Tenant::issuer).toList());
        doc.put("bearer_methods_supported", List.of("header"));
        this.document = Collections.unmodifiableMap(doc);
    }

    @GetMapping(path = SecurityConfig.METADATA_PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> metadata() {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(MAX_AGE)).body(document);
    }
}
