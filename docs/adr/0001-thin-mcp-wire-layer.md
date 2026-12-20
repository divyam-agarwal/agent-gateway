# ADR-0001: Spring Boot MVC with a hand-written thin MCP wire layer

- Status: Accepted
- Date: 2026-12-20

## Context

The gateway sits between agents and downstream MCP servers and must give every message an explicit
verdict. It has to decide how to handle the MCP protocol: re-host it through an SDK, write a thin wire
layer by hand, or build on a non-blocking stack. The owner has 8–10 h/week, so complexity matters.

## Decision

Option B: Spring Boot MVC on virtual threads plus a hand-written, thin MCP wire layer (JSON-RPC framing,
MCP Streamable HTTP, protocol-aware passthrough). The MCP Java SDK is still used for the mock CRM server,
the scripted test agent and conformance tests, but never on the enforcement path (`gateway/src/main`).

## Alternatives considered

| | Approach | Why not (or why) |
|---|---|---|
| A | Spring Boot + MCP Java SDK on both sides, re-hosting each downstream tool as an SDK handler | Fastest start, but the gateway only sees messages the SDK models, so unknown features are silently dropped, and two sessions per agent must be reconciled. |
| **B** | **Spring Boot MVC on virtual threads + thin hand-written wire layer** | **Chosen.** Protocol-aware passthrough like real gateways, an explicit verdict per message, plain blocking Java. Costs about 1–2 extra weeks in M1 and means owning a security-critical parser. |
| C | Netty / WebFlux, non-blocking | Closest to Envoy-class data planes, but reactive complexity is too costly at this time budget; virtual threads suffice at demo scale. A Go rewrite (stretch) is the better data-plane credential. |

## Security consequences

- Every agent-to-gateway method gets an explicit verdict; unknown methods are denied (default-deny)
  instead of being dropped or proxied implicitly by an SDK.
- The gateway owns a security-critical parser. Malformed input (batches, non-objects, bad `jsonrpc`,
  non-string `method`) must be rejected with `-32600` and never forwarded; this is tested directly.
- No SDK on the enforcement path means no SDK-specific parsing quirks or dependency CVEs there, at the
  cost of carrying the conformance burden ourselves (mitigated by SDK-based conformance tests).
- Plain blocking code on virtual threads keeps the control flow auditable.

## Status

Accepted by the owner (design spec §4.1).
