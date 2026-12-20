plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.security.oauth2.resource.server)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.boot.starter.security.oauth2.resource.server.test)
    testImplementation(libs.spring.boot.resttestclient)
    testImplementation(libs.spring.boot.restclient)
    testImplementation(project(":mock-crm"))
    // MCP Java SDK as an independent agent-side client in the end-to-end test only (never main: ADR-0001).
    testImplementation(platform(libs.mcp.bom))
    testImplementation("io.modelcontextprotocol.sdk:mcp")
    testImplementation("io.modelcontextprotocol.sdk:mcp-json-jackson3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
