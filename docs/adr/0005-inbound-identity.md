# ADR-0005: Inbound identity — bearer tokens from an issuer allow-list

- Status: Accepted
- Date: 2026-12-20

## Context

In M1 anyone who could reach `/mcp` could use every downstream tool. M2 has to answer, on every
request, *which tenant, which user and which agent is calling*, before anything is forwarded, so that
later milestones (agent registry, session binding, per-tool policy, audit) have an identity to act
on. The MCP authorization specification (2025-11-25) makes an MCP server an OAuth 2.1 resource
server: it validates access tokens issued by an authorization server, advertises that server through
OAuth 2.0 Protected Resource Metadata (RFC 9728), and **MUST NOT accept tokens that were not issued
for it**.

The identity provider is Keycloak, one realm per tenant. Every realm has its own issuer URL and its
own signing keys. The gateway serves several tenants from one deployment.

## Decision

The gateway is an OAuth 2.0 resource server built on Spring Security (Nimbus JOSE underneath).

1. **Bearer tokens in the `Authorization` header only.** Query and form parameters are ignored, so
   tokens do not land in access logs, proxy logs or browser history. Missing token: 401 without an
   `error` parameter (RFC 6750 §3.1).
2. **Issuer allow-list with configured key locations.** `gateway.tenants[]` lists `{id, issuer,
   jwks-uri}`. A token's `iss` must equal one configured issuer exactly; that tenant's keys are
   fetched only from its configured `jwks-uri` (lazily, cached, refetch on unknown `kid` rate-limited).
   Nothing is discovered from the token: no OpenID discovery from `iss`, no `jku`/`x5u` header.
3. **RS256 only.** Keycloak's default. The algorithm is pinned, so `none`, HMAC with a public key as
   the secret, or a weaker algorithm cannot be substituted.
4. **Claims.** `exp` and `iat` required, 30 s clock skew; `aud` must contain `gateway.resource-id`
   (a string `aud` is accepted when it equals it); `typ` must be `Bearer`; `azp` and `sub` present
   and non-blank.
5. **Who is who.** Tenant = the matched issuer's realm; user = `sub`; agent = `azp` (the OAuth client
   the token was issued to). The rest of the gateway sees only `CallerIdentity(tenantId, userSub,
   agentClientId)`; the raw token is not kept after validation, never logged and never forwarded to
   a downstream server.
6. **One endpoint for all tenants.** `/mcp` serves every tenant; the tenant comes from the token's
   issuer. The 401 challenge is `WWW-Authenticate: Bearer resource_metadata="<origin>/.well-known/
   oauth-protected-resource/mcp"` (plus `error="invalid_token"` when a token was presented, and no
   `error_description`). The metadata document lists `resource`, every tenant's issuer under
   `authorization_servers`, and `bearer_methods_supported: ["header"]`. Both URLs are built from
   configuration, never from the request's Host header.
7. **Deny by default.** Only `GET /actuator/health` and the metadata document are unauthenticated.
   Every other path, method and dispatcher type (including the SSE `GET /mcp` stream, streamed
   `POST` responses and the error page) requires a valid token.
8. **No `scope` in M2.** Nothing is scope-gated until per-tool policy (M3); the metadata document has
   no `scopes_supported` and the challenge no `scope`. A token's scopes are ignored.

### Why each check

- **Configured JWKS URI, not discovery from `iss`.** The token is attacker-supplied. Fetching keys
  from a URL derived from it is server-side request forgery (the gateway would fetch whatever URL an
  attacker writes, including internal addresses) and issuer confusion (an attacker who runs any
  issuer can sign tokens the gateway then trusts). With an allow-list, an unknown issuer is refused
  without any network call. It also lets the public issuer URL (what agents and tokens see) differ
  from the in-cluster URL the gateway fetches keys from.
- **`aud` = the gateway's resource identifier.** RFC 8707 resource indicators and the MCP
  specification's "MUST NOT accept tokens not intended for it": without it, a token a user obtained
  for some other service in the same realm could be replayed against the gateway, and a token for
  the gateway could be replayed elsewhere. Keycloak needs an audience mapper on the agent clients to
  put the resource in `aud`.
- **`typ` = `Bearer`.** Keycloak signs ID tokens, refresh tokens and access tokens with the same
  realm keys; `typ` is how it tells them apart. Without the check, an ID token (audience: the client)
  would only be stopped by the audience check, and a refresh token not reliably at all.
- **`azp` = agent, `sub` = user.** In the delegated model the agent acts *for* a user; both matter.
  `azp` is the client the token was issued to, which is exactly the agent; `sub` is the user who
  authorised it. A token missing either cannot be attributed and is refused rather than half-trusted.
- **Header only, and no reasons in the 401.** The failure reason (wrong audience, unknown key,
  expired) helps someone probing the configuration and does not help a legitimate agent, which can
  only get a new token either way. Operators get the reason in the gateway's INFO log, sanitised.

### Demo-only grant

The demo and the end-to-end test obtain user tokens with the Resource Owner Password Credentials
grant ("direct access grants"), enabled only on the demo agent clients in the demo realms. OAuth 2.1
removes this grant, and production agents should use authorization code + PKCE with the RFC 8707
`resource` parameter. The gateway cannot tell which grant produced a token, and does not need to: it
validates the same signature and claims either way, so enabling ROPC on demo clients changes nothing
about what the gateway accepts. The demo realm exports label it demo-only.

## Alternatives considered

- **Hand-written servlet filter on Nimbus JOSE.** Full control, every line visible. But JWKS caching,
  rotation, rate-limited refetch and every error path would be security-critical code we own, with no
  benefit over Spring Security's resource server, which also guarantees nothing reaches a controller
  unauthenticated.
- **A sidecar (oauth2-proxy, Envoy JWT filter) in front of the gateway.** Realistic in production, but
  it hides the identity logic this project exists to show, and the gateway would still have to trust
  a header from the sidecar.
- **Discovering keys from `iss` (OpenID discovery) or trusting `jku`.** Rejected for the SSRF and
  issuer-confusion reasons above.
- **One endpoint per tenant (`/t/{tenant}/mcp`) with per-tenant metadata.** Unambiguous discovery:
  each tenant's metadata would list one authorization server. But it changes every URL, and the
  tenant in the path would be a second source of truth that must match the issuer. RFC 9728 allows
  several authorization servers and leaves the choice to the client; the demo agents are configured
  with their realm, so the ambiguity does not arise there. Revisit if a public multi-tenant
  deployment needs zero-configuration discovery.
- **Spring Security 7's built-in RFC 9728 filter.** The resource-server configurer installs it
  unconditionally; it derives `resource` from the request URL (Host header) and cannot set
  `Cache-Control`. The gateway keeps `/.well-known/**` in a separate, resource-server-free filter
  chain so that filter never sees a request, and serves the document from configuration instead.

## Security consequences

- Every `/mcp` request now needs a currently valid token from a configured tenant; exhausting
  sessions or calling tools needs an identity.
- New trust: the configured issuers and their JWKS endpoints. A compromised realm key compromises that
  tenant only; the other tenants' decoders use their own keys.
- JWKS unavailable: cached keys keep working until the cache expires; then that tenant's tokens are
  refused with 401 (fail closed), other tenants unaffected, and startup does not depend on Keycloak.
- Tokens are not revocable at the gateway: a token stays valid until `exp`. Revoking an agent is the
  registry's job (ADR-0006), checked on every request.
- The token never leaves the gateway: downstream servers get no `Authorization` header (gateway-minted
  delegated tokens are ADR-0002's subject, later).

## Status

Accepted for M2. Follow-ups: `scope` and per-tool policy (M3); whether Keycloak honours the RFC 8707
`resource` request parameter is unverified and not relied upon (the audience mapper is).
