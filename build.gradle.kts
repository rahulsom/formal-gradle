import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.extra.wtp.EclipseWtpFormatterStep

plugins {
    base
    id("com.diffplug.spotless") version "8.12.0"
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
