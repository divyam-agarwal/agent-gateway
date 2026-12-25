#!/usr/bin/env bash
# M2 demo against the compose stack (docker compose up --build -d): an acme admin registers the agent
# client "coding-agent"; Alice's coding agent initializes, lists tools and reads a file through the
# gateway; the admin revokes the agent; the same call is then refused with 403.
#
# Re-runnable: the registry lives in Postgres until `docker compose down -v`, so on a second run the
# agent is already registered (and revoked by the previous run). The script then reinstates it.
#
# Needs bash, curl and jq. DEMO ONLY: tokens are obtained with the Resource Owner Password grant and
# the demo-only credentials committed in deploy/keycloak/*.json. Real agents use authorization code +
# PKCE; the gateway validates the resulting access token the same way.
set -euo pipefail

KEYCLOAK=${KEYCLOAK:-http://localhost:8180}
GATEWAY=${GATEWAY:-http://localhost:8080}
REALM=acme
AGENT=coding-agent

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

# token <client_id> <client_secret or ""> <username>
token() {
    local args=(-d grant_type=password -d "client_id=$1" -d "username=$3" -d "password=demo-only-$3-password")
    [[ -n $2 ]] && args+=(-d "client_secret=$2")
    curl -sf "$KEYCLOAK/realms/$REALM/protocol/openid-connect/token" "${args[@]}" | jq -r .access_token
}

# mcp <token> <session or ""> <json body>: prints the JSON-RPC message the gateway answered with
# (also when it answers as an SSE stream); the HTTP status goes to $tmp/status, headers to $tmp/headers.
mcp() {
    local headers=(-H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream'
                   -H "Authorization: Bearer $1")
    [[ -n $2 ]] && headers+=(-H "Mcp-Session-Id: $2" -H 'MCP-Protocol-Version: 2025-11-25')
    curl -s -o "$tmp/raw" -D "$tmp/headers" -w '%{http_code}' -X POST "$GATEWAY/mcp" "${headers[@]}" -d "$3" \
        > "$tmp/status"
    if grep -q '^data:' "$tmp/raw"; then sed -n 's/^data: *//p' "$tmp/raw" | tail -n 1; else cat "$tmp/raw"; fi
}
status() { echo "HTTP $(cat "$tmp/status")"; }

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

step "Waiting for the gateway"
for _ in $(seq 60); do curl -sf "$GATEWAY/actuator/health" >/dev/null && break; sleep 2; done
curl -sf "$GATEWAY/actuator/health" | jq -c .

step "Protected resource metadata (unauthenticated)"
curl -sf "$GATEWAY/.well-known/oauth-protected-resource/mcp" | jq -c .

step "No token: 401 with a resource_metadata challenge"
curl -s -o /dev/null -D - -X POST "$GATEWAY/mcp" -H 'Content-Type: application/json' -d '{}' \
    | grep -iE '^(HTTP|www-authenticate)'

# claims <jwt>: the token's payload as JSON (base64url, padding restored for @base64d).
claims() {
    jq -R 'split(".")[1] | gsub("-"; "+") | gsub("_"; "/") | . + ("=" * ((4 - length % 4) % 4)) | @base64d
           | fromjson' <<<"$1"
}

step "Alice's token for $AGENT"
ALICE=$(token "$AGENT" "demo-only-$REALM-$AGENT-secret" alice)
echo "access token claims:"
claims "$ALICE" | jq -c '{iss, aud, azp, typ, sub, preferred_username}'
# The registry records the owner by sub (a Keycloak UUID); preferred_username is for display only.
ALICE_SUB=$(claims "$ALICE" | jq -r .sub)

step "acme-admin gets a token (client gateway-admin-cli) and registers $AGENT, owned by Alice's sub"
ADMIN=$(token gateway-admin-cli "" acme-admin)
code=$(curl -s -o "$tmp/register" -w '%{http_code}' -X POST "$GATEWAY/admin/agents" \
    -H "Authorization: Bearer $ADMIN" -H 'Content-Type: application/json' \
    -d "{\"clientId\":\"$AGENT\",\"displayName\":\"Coding agent\",\"ownerSub\":\"$ALICE_SUB\"}")
jq -c . "$tmp/register"
case $code in
    201) ;;
    409) echo "already registered (an earlier run; the registry persists until docker compose down -v): reinstating"
         curl -sf -X POST "$GATEWAY/admin/agents/$AGENT/reinstate" -H "Authorization: Bearer $ADMIN" | jq -c . ;;
    *) echo "registering $AGENT failed: HTTP $code" >&2; exit 1 ;;
esac

step "initialize"
mcp "$ALICE" "" '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"m2-demo","version":"1"}}}' \
    | jq -c '{serverInfo: .result.serverInfo, protocolVersion: .result.protocolVersion}'
status
SID=$(grep -i '^mcp-session-id:' "$tmp/headers" | cut -d' ' -f2 | tr -d '\r' || true)
if [[ -z $SID ]]; then
    echo "initialize returned no Mcp-Session-Id (HTTP $(cat "$tmp/status")): is $AGENT registered and ACTIVE?" >&2
    cat "$tmp/raw" >&2; echo >&2
    exit 1
fi
echo "session: $SID"
mcp "$ALICE" "$SID" '{"jsonrpc":"2.0","method":"notifications/initialized"}' >/dev/null

step "tools/list"
mcp "$ALICE" "$SID" '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' | jq -r '.result.tools[].name'

CALL='{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"fs.read_text_file","arguments":{"path":"/workspace/src/hello.txt"}}}'
step "tools/call fs.read_text_file /workspace/src/hello.txt"
mcp "$ALICE" "$SID" "$CALL" | jq -r '.result.content[0].text // .'
status

step "acme-admin revokes $AGENT"
curl -s -X POST "$GATEWAY/admin/agents/$AGENT/revoke" -H "Authorization: Bearer $ADMIN" | jq -c .

step "The same call again: refused before anything is forwarded"
mcp "$ALICE" "$SID" "$CALL" | jq -c .
status
