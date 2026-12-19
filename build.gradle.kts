import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.extra.wtp.EclipseWtpFormatterStep
import com.github.rahulsom.waena.WaenaExtension
import nebula.plugin.release.ReleasePlugin
import org.gradle.testretry.TestRetryTaskExtension

buildscript {
    dependencies {
        components {
            // JReleaser still uses the signing API removed in JGit 7.
            listOf("com.diffplug.spotless:spotless-plugin-gradle", "com.diffplug.spotless:spotless-lib-extra")
                .forEach { module ->
                    withModule(module) {
                        allVariants {
                            withDependencies {
                                removeAll { dependency -> dependency.group == "org.eclipse.jgit" }
                            }
                        }
                    }
                }
        }
    }
}

plugins {
    base
    id("com.github.rahulsom.waena.root") version "0.29.0" apply false
    id("com.github.rahulsom.waena.published") version "0.29.0" apply false
    id("com.diffplug.spotless") version "8.12.0"
    id("org.gradle.test-retry") version "1.6.6" apply false
}

// Waena needs Gradle 9's Groovy runtime; JReleaser still uses APIs removed in Gradle 10.
val supportsWaena = GradleVersion.current().baseVersion.let {
    it >= GradleVersion.version("9.0") && it < GradleVersion.version("10.0")
}
extra.set("supportsWaena", supportsWaena)
if (supportsWaena) {
    apply(plugin = "com.github.rahulsom.waena.root")
}

allprojects {
    group = "io.github.rahulsom"
    version = providers.gradleProperty("releaseVersion").getOrElse("0.1.0-SNAPSHOT")
    val target = this
    // Waena applies release version inference to published subprojects too.
    plugins.withType<ReleasePlugin> {
        target.version = rootProject.version
    }
}

val ciTestRetries = providers.environmentVariable("CI")
    .map { if (it.equals("true", ignoreCase = true)) 1 else 0 }
    .orElse(0)

subprojects {
    plugins.withId("java") {
        apply(plugin = "org.gradle.test-retry")
        tasks.withType<Test>().configureEach {
            extensions.configure<TestRetryTaskExtension> {
                maxRetries.set(ciTestRetries)
            }
        }
    }
}

if (supportsWaena) {
    configure<WaenaExtension> {
        publishModes.set(setOf(WaenaExtension.PublishMode.Central, WaenaExtension.PublishMode.GitHub))
    }
}

repositories {
    mavenCentral()
}

fun sourceFiles(vararg patterns: String) = fileTree(rootDir) {
    include(*patterns)
    exclude("**/build/**", "**/.gradle/**", "**/.git/**", "**/.idea/**", "**/.kotlin/**", "**/node_modules/**")
}

spotless {
    encoding = Charsets.UTF_8
    lineEndings = LineEnding.UNIX

    java {
        target(sourceFiles("**/*.java"))
        palantirJavaFormat()
        trimTrailingWhitespace()
        endWithNewline()
    }

    kotlinGradle {
        target(sourceFiles("**/*.gradle.kts"))
        ktlint()
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("javascript") {
        target(sourceFiles("scripts/*.mjs", "docs/src/docs/resources/highlightjs/languages/*.js"))
        prettier().config(mapOf("tabWidth" to 4, "printWidth" to 120))
        trimTrailingWhitespace()
        endWithNewline()
    }

    json {
        target(sourceFiles("**/*.json"))
        gson().indentWithSpaces(2)
        trimTrailingWhitespace()
        endWithNewline()
    }

    yaml {
        target(sourceFiles("**/*.yaml", "**/*.yml"))
        prettier().config(mapOf("tabWidth" to 2))
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("html") {
        target(sourceFiles("**/*.html"))
        prettier().config(mapOf("tabWidth" to 4, "printWidth" to 120))
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("xml") {
        target(sourceFiles("**/*.xml", "**/*.svg"))
        eclipseWtp(EclipseWtpFormatterStep.XML).configFile("config/spotless/xml.prefs")
        trimTrailingWhitespace()
        endWithNewline()
    }

    asciidoc {
        target(sourceFiles("**/*.adoc"))
        adocfmt().formatTables(false)
        endWithNewline()
    }

    format("misc") {
        target(
            sourceFiles(
                ".editorconfig", ".gitignore", ".gitattributes", "**/*.properties", "**/*.prefs",
                "**/*.allium", "**/*.tla", "**/*.cfg", "**/*.als"
            )
        )
        leadingTabsToSpaces(4)
        trimTrailingWhitespace()
        endWithNewline()
    }
}
