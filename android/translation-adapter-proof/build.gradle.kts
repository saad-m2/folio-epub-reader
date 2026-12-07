import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.0.21"
}

group = "org.leafreader.translation"
version = "0.1.0-proof"

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

// The shared, language-neutral fixtures stay in the repository's tests/fixtures directory.
// They are read in place; this module never copies or forks them.
val protocolFixture = providers.gradleProperty("cloudProtocolFixture")
    .map { file(it) }
    .orElse(file("../../tests/fixtures/cloud-protocol-responses.json"))
val requestAuthFixture = providers.gradleProperty("cloudRequestAuthFixture")
    .map { file(it) }
    .orElse(file("../../tests/fixtures/cloud-provider-request-auth.json"))

tasks.test {
    useJUnitPlatform()

    inputs.file(protocolFixture)
    inputs.file(requestAuthFixture)
    systemProperty("leaf.adapters.protocolFixture", protocolFixture.get().absolutePath)
    systemProperty("leaf.adapters.requestAuthFixture", requestAuthFixture.get().absolutePath)

    testLogging {
        events(TestLogEvent.PASSED, TestLogEvent.SKIPPED, TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = false
    }
}
