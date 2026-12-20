# Prerequisite (run on the host first): ./gradlew :mock-crm:bootJar
# Build from the repository root: docker build -f mock-crm/Dockerfile -t mock-crm .
FROM eclipse-temurin:21-jre

RUN useradd --system --no-create-home --uid 10001 crm
COPY mock-crm/build/libs/mock-crm.jar /app/mock-crm.jar
USER 10001

EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/mock-crm.jar"]
