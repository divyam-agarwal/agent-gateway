# Agent Gateway

AI agents call tools over MCP with whatever credentials they were handed, and nobody can later say which
agent, acting for which user, was allowed to call which tool on which resource. Agent Gateway sits in front
of the agents' MCP tool calls and answers that on every call: identity, policy decision, a gateway-minted
scoped token, forward, inspect the result, audit, plus an instant kill switch.

**Status: M2 complete** (transparent MCP proxy with inbound OAuth: every `/mcp` call carries a
validated Keycloak access token, and only registered agents are served). See `docs/adr/` for design decisions and
`docs/superpowers/specs/` for the full design.

## Architecture

```
Agent ──MCP/HTTP + Bearer(Keycloak JWT)──▶ Gateway (single Spring Boot app, two logical planes)
                                             data plane:  /mcp endpoint
                                             control plane: /admin API (agents, tools, policies, kill switch)
                                             token service: /.well-known/jwks.json (gateway signing key)
   Keycloak (authn)  Vault dev (downstream secrets)  Postgres (registry, audit)  Ollama/HF (Prompt Guard, opt.)
   Downstream: official filesystem MCP server — stdio, spawned by the gateway as a child process
               (demo repo mounted read-only) · mock CRM MCP server — Streamable HTTP (Java, SDK)
```

Target architecture; components arrive milestone by milestone.

## Quickstart (M2)

Prerequisites: Docker (with Compose); `bash`, `curl` and `jq` for the demo script. The images build
their own jars, so nothing needs to be built on the host. (JDK 21 and, for the stdio end-to-end test,
Node 22 are only needed to run `./gradlew build` on the host.)

```
docker compose up --build -d
demo/m2-demo.sh
docker compose down -v
```

This starts, all published on `127.0.0.1` only:

- the gateway on `http://localhost:8080/mcp`;
- Keycloak 26.8.3 on `http://localhost:8180` (dev mode) with two demo realms, one per tenant, imported
  from `deploy/keycloak/`: **acme** (users `alice`, `bob`, `acme-admin`; agent clients `coding-agent`,
  `support-agent`; admin client `gateway-admin-cli`) and **globex** (users `carol`, `globex-admin`;
  agent client `coding-agent`; `gateway-admin-cli`);
- Postgres 18 for the gateway's agent registry (not published; kept across `up`/`down`, empty again
  after `docker compose down -v`);
- behind the gateway: `fs`, the official filesystem MCP server
  (`@modelcontextprotocol/server-filesystem@2.5.0`, stdio, a child process of the gateway) serving
  `demo/workspace` read-only at `/workspace`, and `crm`, the mock CRM MCP server (Streamable HTTP,
  not published). Their tools are offered as `fs.<tool>` and `crm.<tool>`.

`demo/m2-demo.sh` gets Alice's token for `coding-agent`, gets an admin token for `acme-admin`
(client `gateway-admin-cli`) and registers `coding-agent` with the admin API, owned by Alice's `sub`
(reinstating it instead if an earlier run already registered it), then `initialize`, `tools/list` and
`fs.read_text_file` on `/workspace/src/hello.txt` through the gateway; then the admin revokes the
agent and the same call is refused with HTTP 403 (`-32005`) before anything is forwarded. The script
can be re-run without `docker compose down -v`.

What the gateway enforces (ADR-0005, ADR-0006):

- `/mcp` and `/admin/**` need `Authorization: Bearer <access token>` from a configured realm
  (`iss` on the allow-list, RS256, `aud` containing `http://localhost:8080/mcp`, `typ` `Bearer`,
  `azp` and `sub` present). Otherwise 401 with
  `WWW-Authenticate: Bearer resource_metadata="http://localhost:8080/.well-known/oauth-protected-resource/mcp"`.
- The calling agent (`azp`) must be registered and active in the caller's tenant (else 403); each MCP
  session belongs to the (tenant, user, agent) that created it (anyone else gets 404); at most 10 live
  sessions per principal.
- `/admin/agents` needs the realm role `gateway-admin` in a token issued to an admin client
  (`azp` in `gateway.admin-clients`, default `gateway-admin-cli`; else 403) and only ever acts on the
  admin's own tenant. An admin's token obtained through an agent client is the agent's, not an admin's.

> **Demo-only credentials.** Every password and client secret in `deploy/keycloak/*.json` and
> `docker-compose.yml` is a public `demo-only-…` placeholder (user `alice` has password
> `demo-only-alice-password`; the acme `coding-agent` secret is `demo-only-acme-coding-agent-secret`;
> the Keycloak admin console at `http://localhost:8180` is `admin` / `demo-only-keycloak-admin-password`).
> Never reuse them, and do not expose this stack on a network.
>
> The demo clients have the Resource Owner Password grant ("direct access grants") enabled so the
> script can get Alice's token without a browser. That grant is deprecated in OAuth 2.1 and is
> confined to these demo realms: **production agents use the authorization code flow with PKCE**
> (the demo agent clients already require S256 PKCE for it). The gateway validates the resulting
> access token identically either way.

To use your own MCP client, point it at the Streamable HTTP URL `http://localhost:8080/mcp` and have it
send a bearer token obtained from
`http://localhost:8180/realms/acme/protocol/openid-connect/token` for a registered agent client.
Only `tools/*` and `ping` are served; `resources/*`, `prompts/*` and every other method are refused
with `-32601` (ADR-0003).

If your network intercepts TLS, the image builds' npm and Maven downloads need your proxy's CA
bundle: pass it as the optional build secret `extra_ca_certs` (for example via a `build.secrets`
entry in a local compose override file). It is used for those downloads only and is not stored in
an image.

## Build

```
./gradlew build
```

Requires JDK 21. The end-to-end test (`EndToEndTest`: the official MCP Java SDK client against the
gateway, with the real filesystem server and the mock CRM behind it) also needs Node 22 and npm; it
installs the pinned filesystem server into `gateway/build/e2e-node` and is skipped where Node is
absent. `KeycloakEndToEndTest` runs Keycloak 26.8.3 (importing the committed realm exports) and
Postgres 18 with Testcontainers, so the build needs Docker.
