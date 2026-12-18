plugins {
    base
    id("org.asciidoctor.jvm.convert.classic") version "5.2.0"
}

repositories {
    mavenCentral()
}

tasks.asciidoctor {
    baseDirFollowsSourceDir()
    attributes(mapOf("masthead-image" to "images/formal-elephant.svg"))
    inputs.dir(rootProject.layout.projectDirectory.dir("plugin/src/integrationTest/resources/examples"))
    inputs.files("src/docs/asciidoc/docinfo.html", "src/docs/asciidoc/docinfo-header.html")
    resources {
        from("src/docs/resources") {
            include("llms.txt")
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
