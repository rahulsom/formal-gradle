plugins {
    id("java-library")
    `maven-publish`
    alias(libs.plugins.waena.published) apply false
}

if (rootProject.extra["supportsWaena"] as Boolean) {
    apply(plugin = libs.plugins.waena.published.get().pluginId)
} else {
    // Keep local publications available when Waena's release tooling is incompatible.
    publishing.publications.register<MavenPublication>("nebula") {
        from(components["java"])
    }
}

description = "State readers and finite-model verification support for JVM conformance checks"

repositories {
    mavenCentral()
}

java {
    withSourcesJar()
    withJavadocJar()
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(libs.jackson.core)
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useJUnitJupiter(libs.versions.junit.jupiter.get())
            dependencies {
                implementation(libs.assertj)
            }
        }
    }
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).addBooleanOption("Werror", true)
}

tasks.check {
    dependsOn(tasks.javadoc)
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom.description.set(project.description)
    }
}
