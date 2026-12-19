plugins {
    base
    id("org.asciidoctor.jvm.convert.classic") version "5.2.0"
}

repositories {
    mavenCentral()
}

val highlightJsVersion = "11.11.1"
val highlightJs = configurations.create("highlightJs") {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    add(highlightJs.name, "org.webjars.npm:highlightjs__cdn-assets:$highlightJsVersion")
}

val prepareHighlightJs = tasks.register<Sync>("prepareHighlightJs") {
    from(provider { zipTree(highlightJs.singleFile) }) {
        val prefix = "META-INF/resources/webjars/highlightjs__cdn-assets/$highlightJsVersion/"
        include("${prefix}highlight.min.js", "${prefix}styles/github.min.css", "${prefix}LICENSE")
        eachFile { path = path.removePrefix(prefix) }
        includeEmptyDirs = false
    }
    from("src/docs/resources/highlightjs")
    into(layout.buildDirectory.dir("highlightjs"))
}

val checkHighlightJs = tasks.register<Exec>("checkHighlightJs") {
    dependsOn(prepareHighlightJs)
    inputs.files(prepareHighlightJs)
    inputs.file(rootProject.layout.projectDirectory.file("scripts/docs-highlighting.test.mjs"))
    inputs.dir(rootProject.layout.projectDirectory.dir("plugin/src/integrationTest/resources/verifiers"))
    workingDir(rootProject.layout.projectDirectory)
    commandLine("node", "--test", "scripts/docs-highlighting.test.mjs")
}

tasks.asciidoctor {
    dependsOn(prepareHighlightJs)
    baseDirFollowsSourceDir()
    sources {
        include("index.adoc")
    }
    asciidoctorj {
        fatalWarnings(".*")
    }
    attributes(
        mapOf(
            "masthead-image" to "images/formal-elephant.svg",
            "highlightjsdir" to "highlightjs"
        )
    )
    inputs.dir("src/docs/asciidoc/partials")
    inputs.dir(rootProject.layout.projectDirectory.dir("plugin/src/integrationTest"))
    inputs.dir(rootProject.layout.projectDirectory.dir("formal-verification-support/src/test"))
    inputs.files("src/docs/asciidoc/docinfo.html", "src/docs/asciidoc/docinfo-header.html")
    resources {
        from("src/docs/resources") {
            include("llms.txt")
        }
        from(prepareHighlightJs) {
            into("highlightjs")
        }
        from(rootProject.layout.projectDirectory.dir("images")) {
            include("formal-elephant.svg", "formal-elephant-face.svg")
            into("images")
        }
    }
}

tasks.assemble {
    dependsOn(tasks.asciidoctor)
}

tasks.check {
    dependsOn(checkHighlightJs)
}
