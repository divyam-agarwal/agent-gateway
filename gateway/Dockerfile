# Prerequisite (run on the host first): ./gradlew :gateway:bootJar
# Build from the repository root: docker build -f gateway/Dockerfile -t agent-gateway .

# The filesystem MCP server is installed with npm in a Node image; only the node binary and the
# installed package reach the runtime image (no npm, no package cache).
# Behind a TLS-intercepting proxy, pass its CA bundle as the optional build secret extra_ca_certs
# (docker build --secret id=extra_ca_certs,src=<bundle.pem>); it is used for this download only and
# never stored in an image layer.
FROM node:22-bookworm-slim AS fs-server
RUN --mount=type=secret,id=extra_ca_certs,required=false \
    if [ -s /run/secrets/extra_ca_certs ]; then export NODE_EXTRA_CA_CERTS=/run/secrets/extra_ca_certs; fi \
    && npm i -g --no-audit --no-fund @modelcontextprotocol/server-filesystem@2.5.0

FROM eclipse-temurin:21-jre

COPY --from=fs-server /usr/local/bin/node /usr/local/bin/node
COPY --from=fs-server /usr/local/lib/node_modules/@modelcontextprotocol /usr/local/lib/node_modules/@modelcontextprotocol
RUN ln -s /usr/local/lib/node_modules/@modelcontextprotocol/server-filesystem/dist/index.js \
        /usr/local/bin/mcp-server-filesystem \
    && node --version && test -x /usr/local/bin/mcp-server-filesystem

# Non-root: the gateway and the stdio children it spawns run as this user.
RUN useradd --system --no-create-home --uid 10002 gateway
COPY gateway/build/libs/gateway.jar /app/gateway.jar
USER 10002

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/gateway.jar"]
