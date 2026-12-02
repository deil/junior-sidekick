plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.kotlin.serialization)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

dependencies {
    implementation(project(":core"))
    implementation(project(":sandbox-bwrap"))

    compileOnly(platform(libs.spring.boot.bom))
    implementation(platform(libs.ktor.bom))
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.encoding)
    api(libs.slack.api.client)

    compileOnly(libs.spring.boot)
    compileOnly(libs.spring.context)
    compileOnly(libs.spring.web)
    implementation(libs.kotlin.reflect)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.jsoup)
    implementation(libs.flexmark.html2md)

    implementation(libs.koog.agents)
    implementation(libs.koog.agents.mcp)
    implementation(libs.mcp.client)
    implementation(libs.mcp.core)
    implementation(libs.mcp.client.security) {
        exclude(group = "org.springframework.ai", module = "spring-ai-mcp")
        exclude(group = "io.modelcontextprotocol.sdk", module = "mcp")
        exclude(group = "org.springframework.security", module = "spring-security-config")
    }

    testImplementation(platform(libs.spring.boot.bom))
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.spring.boot)
    testImplementation(libs.spring.context)
    testImplementation(libs.spring.test)
    testImplementation(libs.spring.web)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(libs.jgit.core)
    testImplementation(libs.mockito.core)
    testRuntimeOnly(libs.junit.platform.launcher)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

tasks.withType<Test> { useJUnitPlatform() }
