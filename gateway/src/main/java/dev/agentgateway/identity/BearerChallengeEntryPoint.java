package dev.agentgateway.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

/**
 * The 401 for every unauthenticated request, written deliberately rather than by Spring's default
 * entry point (which copies the internal failure reason into {@code error_description}):
 *
 * <ul>
 *   <li>{@code WWW-Authenticate: Bearer resource_metadata="<origin>/.well-known/oauth-protected-resource/mcp"}
 *       (RFC 9728 §5.1, as the MCP authorization spec requires), so an agent can discover which
 *       authorization servers to ask. The URL is built from {@code gateway.resource-id}, never from the
 *       request's Host header, so a client cannot make the gateway advertise another origin.
 *   <li>{@code error="invalid_token"} only when a presented bearer token was refused (RFC 6750
 *       §3.1: no error code when the request carried no credentials). No {@code error_description}: why a token
 *       failed (wrong audience, unknown key, expired) helps an attacker probe the configuration and
 *       does not help a legitimate agent, which can only get a new token either way.
 *   <li>JSON body {@code {"error":"invalid_token"}} or {@code {"error":"unauthorized"}}.
 * </ul>
 *
 * <p>The reason is logged at INFO for operators, sanitised: the token (and each of its segments) is
 * masked, control characters are replaced so a crafted claim or path cannot forge log lines, the
 * length is capped, and only the request path is logged, never its query string (where a client
 * might have put a token).
 */
@Component
public class BearerChallengeEntryPoint implements AuthenticationEntryPoint {
    private static final Logger log = LoggerFactory.getLogger(BearerChallengeEntryPoint.class);
    private static final Pattern BEARER = Pattern.compile("^Bearer(?:\\s+(.*))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    private static final int MAX_LOGGED_CHARS = 300;
    /** Token segments shorter than this are not masked separately (they would mask ordinary words). */
    private static final int MIN_MASKED_SEGMENT = 8;

    private final String challenge;

    public BearerChallengeEntryPoint(IdentityProperties properties) {
        URI resource = properties.resourceId();
        String metadataUrl = resource.getScheme() + "://" + resource.getRawAuthority() + SecurityConfig.METADATA_PATH;
        this.challenge = "Bearer resource_metadata=\"" + metadataUrl + "\"";
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException reason)
            throws IOException {
        // A token was presented and refused exactly when bearer authentication failed with an OAuth2
        // error (malformed header, unknown issuer, bad signature or claims). Otherwise the request
        // reached authorization anonymously: no token, or one somewhere the gateway does not read.
        boolean tokenRejected = reason instanceof OAuth2AuthenticationException;
        log.info("401 for {} {}: {}{}", request.getMethod(), sanitize(request.getRequestURI(), null),
                tokenRejected ? "invalid bearer token: " : "no bearer token: ",
                sanitize(reason.getMessage(), presentedToken(request)));
        if (response.isCommitted()) {
            // E.g. an event stream already under way: writing now would corrupt it, and the status
            // can no longer change. The request goes no further either way.
            log.warn("401 for {} not written: response already committed", sanitize(request.getRequestURI(), null));
            return;
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
                tokenRejected ? challenge + ", error=\"invalid_token\"" : challenge);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(tokenRejected ? "{\"error\":\"invalid_token\"}" : "{\"error\":\"unauthorized\"}");
    }

    /** What the client sent as a bearer token in the {@code Authorization} header, to mask it in the log. */
    private static String presentedToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null) return null;
        var m = BEARER.matcher(header.strip());
        if (!m.matches()) return null;
        return m.group(1) == null ? "" : m.group(1).strip();
    }

    static String sanitize(String text, String token) {
        if (text == null) return "(no detail)";
        String s = text;
        if (token != null && !token.isEmpty()) {
            s = s.replace(token, "[token]");
            for (String segment : token.split("\\.")) {
                if (segment.length() >= MIN_MASKED_SEGMENT) s = s.replace(segment, "[token]");
            }
        }
        s = CONTROL.matcher(s).replaceAll("?");
        return s.length() > MAX_LOGGED_CHARS ? s.substring(0, MAX_LOGGED_CHARS) + "…" : s;
    }
}
