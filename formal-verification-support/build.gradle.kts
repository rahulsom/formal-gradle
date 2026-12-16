plugins {
    id("java-library")
    `maven-publish`
    id("com.github.rahulsom.waena.published") apply false
}

if (rootProject.extra["supportsWaena"] as Boolean) {
    apply(plugin = "com.github.rahulsom.waena.published")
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
    implementation("com.fasterxml.jackson.core:jackson-core:2.23.1")
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useJUnitJupiter("6.1.3")
            dependencies {
                implementation("org.assertj:assertj-core:3.27.7")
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
