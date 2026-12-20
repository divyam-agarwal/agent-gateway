# Build from the repository root: docker build -f mock-crm/Dockerfile -t mock-crm .
# Build stage: the jar is built here, so the image never depends on host-built artifacts. Behind a
# TLS-intercepting proxy, pass its CA bundle as the optional build secret extra_ca_certs; it is
# imported into this stage's JDK truststore only (never into the runtime image).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY gateway gateway
COPY mock-crm mock-crm
RUN --mount=type=secret,id=extra_ca_certs,required=false \
    if [ -s /run/secrets/extra_ca_certs ]; then \
        mkdir /tmp/ca && cd /tmp/ca \
        && csplit -z -s -f c- /run/secrets/extra_ca_certs '/-----BEGIN CERTIFICATE-----/' '{*}' \
        && for f in c-*; do \
            keytool -importcert -noprompt -cacerts -storepass changeit -alias "extra-$f" -file "$f" >/dev/null 2>&1 || true; \
        done; \
        cd /src; \
    fi \
    && ./gradlew :mock-crm:bootJar --no-daemon --console=plain

FROM eclipse-temurin:21-jre

RUN useradd --system --no-create-home --uid 10001 crm
COPY --from=build /src/mock-crm/build/libs/mock-crm.jar /app/mock-crm.jar
USER 10001

EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/mock-crm.jar"]
