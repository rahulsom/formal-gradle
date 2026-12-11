import org.gradle.plugin.compatibility.compatibility

plugins {
    id("org.gradle.plugin-compatibility") version "1.1.0"
    id("com.gradle.plugin-publish") version "2.2.1"
}

group = "io.github.rahulsom.formal"
version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")
description = "Gradle plugins for Allium, TLA+, and Alloy verification"

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":formal-verification-support"))
    compileOnly("org.alloytools:org.alloytools.alloy.dist:6.2.0")
    testImplementation("org.alloytools:org.alloytools.alloy.dist:6.2.0")
}

testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter("6.1.3")
            dependencies {
                compileOnly("org.jetbrains:annotations:26.1.0")
            }
        }

        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
            }
            targets.configureEach {
                testTask.configure {
                    shouldRunAfter(tasks.test)
                    testLogging {
                        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    }
                    systemProperty("formalGradleTestKitHome", temporaryDir.resolve("test-kit").absolutePath)
                    val checkout = rootProject.layout.projectDirectory
                    systemProperty("formalGradleCheckoutDir", checkout.asFile.absolutePath)
                    systemProperty("formalGradleVersion", project.version.toString())
                    inputs.dir(checkout.dir("formal-verification-support/src/main"))
                    inputs.files(
                        checkout.file("settings.gradle.kts"),
                        checkout.file("build.gradle.kts"),
                        checkout.file(".editorconfig"),
                        checkout.file("formal-verification-support/build.gradle.kts"),
                        checkout.file("config/spotless/xml.prefs"),
                        checkout.file("docs/build.gradle.kts"),
                        layout.projectDirectory.file("build.gradle.kts")
                    )
                }
            }
        }
    }
}

val pluginVersionFile = tasks.register<WriteProperties>("writePluginVersion") {
    destinationFile.set(layout.buildDirectory.file("generated/plugin-version/plugin.properties"))
    property("version", project.version.toString())
}

tasks.processResources {
    from(pluginVersionFile) {
        into("META-INF/formal-gradle")
    }
}

tasks.test {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    systemProperty("formalGradleVersion", project.version.toString())
    val states = rootProject.layout.buildDirectory.dir("formal/tlaplus")
    inputs.dir(states).withPropertyName("formalModels").withPathSensitivity(PathSensitivity.RELATIVE)
    dependsOn(rootProject.tasks.named("tlc"))
    systemProperty("formal.tlaplus.exportDirectory", states.get().asFile.absolutePath)
}

tasks.check {
    dependsOn(testing.suites.named("integrationTest"))
    dependsOn(tasks.javadoc)
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).addBooleanOption("Werror", true)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

gradlePlugin {
    website.set("https://rahulsom.github.io/formal-gradle/")
    vcsUrl.set("https://github.com/rahulsom/formal-gradle.git")
    testSourceSets.add(sourceSets["integrationTest"])
    plugins {
        configureEach {
            compatibility {
                features {
                    configurationCache = true
                }
            }
        }
        create("allium") {
            id = "io.github.rahulsom.formal.allium"
            implementationClass = "com.github.rahulsom.formal.AlliumPlugin"
            displayName = "Formal Gradle Allium"
            description = "Checks Allium specifications"
            tags.set(listOf("formal-verification", "allium"))
        }
        create("tlaplus") {
            id = "io.github.rahulsom.formal.tlaplus"
            implementationClass = "com.github.rahulsom.formal.TlaPlusPlugin"
            displayName = "Formal Gradle TLA+"
            description = "Checks TLA+ models with TLC"
            tags.set(listOf("formal-verification", "tla-plus", "model-checking"))
        }
        create("alloy") {
            id = "io.github.rahulsom.formal.alloy"
            implementationClass = "com.github.rahulsom.formal.AlloyPlugin"
            displayName = "Formal Gradle Alloy"
            description = "Executes commands in Alloy models"
            tags.set(listOf("formal-verification", "alloy", "model-checking"))
        }
    }
}
