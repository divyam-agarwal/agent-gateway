# ADR-0002: Gateway mints delegated tokens (mini-STS)

- Status: Accepted
- Date: 2026-12-20

## Context

For each allowed call the downstream server should receive a short-lived credential that says who the user
is and which agent acts for them (`sub` plus `act`), scoped to one downstream server and tool. Something
has to issue that delegated (`act`) token.

## Decision

Option B: Keycloak authenticates only (users and agent clients). The gateway mints delegated tokens itself
as a mini security token service: ES256-signed JWTs with `iss`=gateway, `sub`=user, `act`={`sub`: agent},
`aud`=downstream server ID, `scope`=tool name, `exp`=now+60 s, `jti` and `tenant`. Downstream servers that
understand it (the mock CRM) validate it against the gateway's JWKS and enforce `aud` and `scope`.

## Alternatives considered

| | Approach | Why not (or why) |
|---|---|---|
| A | Keycloak token exchange with delegation (technical preview) | Closest to vendor products, but it is a preview feature with per-login consent screens and FGAP v2; too fragile for a headless demo. Rejected for now, revisit when it is stable. |
| **B** | **Keycloak authenticates only; gateway mints delegated tokens** | **Chosen.** Full control over the act-chain and a clear design story, at the price of owning more security-critical code. |
| C | Okta developer tenant | Brand-relevant, but a black box with unknown free-tier limits. |

Real RFC 8693 token exchange and ID-JAG are stretch goals.

## Security consequences

- The gateway signing key becomes a high-value secret; compromise lets an attacker mint tokens for any
  user, agent or downstream.
- Minted tokens travel only from gateway to downstream inside one forwarded request and are never given
  to the agent, so there is no holder who could replay them. The residual risk is a compromised downstream
  reusing a token within its 60 s TTL; this goes into the threat model. `jti` is kept for audit
  correlation rather than a deny list.
- Audience and scope binding limits a token to one downstream server and one tool.
- Keycloak's trust is limited to authentication, so a Keycloak misconfiguration cannot by itself widen
  downstream authority.

## Status

Accepted by the owner (design spec §4.2).
