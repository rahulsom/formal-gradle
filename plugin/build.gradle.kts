import org.gradle.plugin.compatibility.compatibility

plugins {
    alias(libs.plugins.plugin.compatibility)
    alias(libs.plugins.plugin.publish)
}

group = "io.github.rahulsom.formal"
version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")
description = "Gradle plugins for Allium, TLA+, Alloy, and OpenJML verification"

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":formal-verification-support"))
    implementation(libs.javapoet)
    implementation(libs.jackson.core)
    compileOnly(libs.alloy)
    testImplementation(libs.alloy)
}

testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter(libs.versions.junit.jupiter.get())
            dependencies {
                compileOnly(libs.annotations)
                implementation(libs.assertj)
            }
        }

        register<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(project())
                implementation(project(":formal-verification-support"))
                runtimeOnly(libs.alloy)
            }
            targets.configureEach {
                testTask.configure {
                    shouldRunAfter(tasks.test)
                    val parallelism = providers.gradleProperty("integrationTestParallelism")
                        .orElse(minOf(4, gradle.startParameter.maxWorkerCount).toString())
                    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
                    systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
                    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
                    systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", parallelism.get())
                    systemProperty("junit.jupiter.execution.parallel.config.fixed.max-pool-size", parallelism.get())
                    testLogging {
                        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    }
                    systemProperty("formalGradleTestKitHome", temporaryDir.resolve("test-kit").absolutePath)
                    val checkout = rootProject.layout.projectDirectory
                    systemProperty("formalGradleCheckoutDir", checkout.asFile.absolutePath)
                    systemProperty("formalGradleVersion", project.version.toString())
                    inputs.dir(checkout.dir("formal-verification-support/src/main"))
                    inputs.dir(checkout.dir("src/main/tlaplus")).withPathSensitivity(PathSensitivity.RELATIVE)
                    inputs.dir(checkout.dir("plugin/src/test")).withPathSensitivity(PathSensitivity.RELATIVE)
                    inputs.files(
                        checkout.file("settings.gradle.kts"),
                        checkout.file("build.gradle.kts"),
                        checkout.file("gradle/libs.versions.toml"),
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

// Compile the conformance tests against the current generator's bindings.
val outcomeModelDirectory = rootProject.layout.projectDirectory.dir("src/main/tlaplus")
val outcomeModels = listOf("TlcOutcome", "AlliumOutcome")
val generatedOutcome = layout.buildDirectory.dir("generated/sources/outcome/integrationTest/java")
val generateOutcomeBinding = tasks.register<JavaExec>("generateOutcomeBinding") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.github.rahulsom.formal.StateBindings")
    args(outcomeModelDirectory.asFile, generatedOutcome.get().asFile)
    args(outcomeModels.map { "$it.bindings" })
    inputs.files(outcomeModels.flatMap { listOf(outcomeModelDirectory.file("$it.bindings"), outcomeModelDirectory.file("$it.tla")) })
        .withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(generatedOutcome)
}

sourceSets["integrationTest"].apply {
    java.srcDir(files(generatedOutcome).builtBy(generateOutcomeBinding))
}

tasks.test {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    systemProperty("formalGradleVersion", project.version.toString())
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
            description = "Checks TLA+ with TLC, TLAPS, Quint, and Apalache"
            tags.set(listOf("formal-verification", "tla-plus", "model-checking", "theorem-proving"))
        }
        create("alloy") {
            id = "io.github.rahulsom.formal.alloy"
            implementationClass = "com.github.rahulsom.formal.AlloyPlugin"
            displayName = "Formal Gradle Alloy"
            description = "Executes commands in Alloy models"
            tags.set(listOf("formal-verification", "alloy", "model-checking"))
        }
        create("openjml") {
            id = "io.github.rahulsom.formal.openjml"
            implementationClass = "com.github.rahulsom.formal.OpenJmlPlugin"
            displayName = "Formal Gradle OpenJML"
            description = "Checks Java Modeling Language specifications with OpenJML"
            tags.set(listOf("formal-verification", "openjml", "jml", "java"))
        }
        create("lean") {
            id = "io.github.rahulsom.formal.lean"
            implementationClass = "com.github.rahulsom.formal.LeanPlugin"
            displayName = "Formal Gradle Lean"
            description = "Checks Lean specifications"
            tags.set(listOf("formal-verification", "lean", "theorem-proving"))
        }
    }
}
