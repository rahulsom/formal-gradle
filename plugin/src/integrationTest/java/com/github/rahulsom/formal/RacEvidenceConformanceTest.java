package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.ToolProvider;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RacEvidenceConformanceTest {
    @TempDir
    Path project;

    @ParameterizedTest
    @ValueSource(strings = {"classpath", "module"})
    void onlyRunsTheInstrumentedApplicationAfterACompleteCompile(String mode) throws IOException {
        assumeTrue(!System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows"));
        var expected =
                SelfVerification.states("RacEvidence", "mode", "outcome", "phase", "executed", "receipt").stream()
                        .filter(state -> mode.equals(state.get("mode"))
                                && List.of("ran", "failed", "rejected").contains(state.get("phase")))
                        .collect(Collectors.toMap(state -> state.get("outcome"), state -> state));
        assertThat(expected).containsOnlyKeys("succeeded", "failed", "interrupted", "missingMain");
        var modular = mode.equals("module");
        installCompilerFixture();
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "rac-evidence"
            """);
        write("build.gradle.kts", /* language=kotlin */ """
                plugins { application; id("io.github.rahulsom.formal.openjml") }
                application {
                    mainClass.set("example.Main")
                    %s
                }
                openjml { downloadBaseUrl.set(layout.projectDirectory.dir("mirror").asFile.toURI().toString()) }
                dependencies { runtimeOnly(files("ordinary-classes")) }
                """.formatted(modular ? "mainModule.set(\"app\")" : ""));
        if (modular) write("src/main/java/module-info.java", "module app {}\n");
        var ordinary = write("ordinary-src/example/Main.java", /* language=JAVA */ """
                package example;
                public class Main {
                    public static void main(String[] args) { System.out.println("ordinary-main"); }
                }
                """);
        var plainClasses = Files.createDirectories(project.resolve("ordinary-classes"));
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", plainClasses.toString(), ordinary.toString()))
                .isZero();

        var main = write("src/main/java/example/Main.java", application("instrumented"));
        succeeds(expected.get("succeeded"));
        for (var outcome : List.of("failed", "interrupted")) {
            Files.writeString(main, application(outcome));
            var result = runner().buildAndFail();
            assertThat(result.task(":openjmlRacRun")).isNull();
            assertThat(result.getOutput()).contains(outcome.equals("interrupted") ? "exit 130" : "exit 1");
            assertThat(expected.get(outcome)).containsEntry("executed", "0").containsEntry("receipt", "0");
            assertThat(project.resolve("build/openjml/rac")).doesNotExist();
            Files.writeString(main, application("instrumented"));
            succeeds(expected.get("succeeded"));
        }

        Files.delete(main);
        write("src/main/java/example/Other.java", "package example; final class Other {}\n");
        assertThat(runner().buildAndFail().getOutput())
                .contains("RAC compilation did not produce the application main class example.Main");
        assertThat(expected.get("missingMain")).containsEntry("executed", "0").containsEntry("receipt", "2");
        assertThat(project.resolve("build/openjml/rac").resolve(OpenJmlExecution.RAC_RECEIPT))
                .exists();
        assertThat(project.resolve("build/openjml/rac/example/Main.class")).doesNotExist();
    }

    private void succeeds(Map<String, String> expected) throws IOException {
        assertThat(expected).containsEntry("executed", "2").containsEntry("receipt", "2");
        assertThat(runner().build().task(":openjmlRacRun").getOutcome()).isEqualTo(SUCCESS);
        assertThat(project.resolve("build/openjml/rac").resolve(OpenJmlExecution.RAC_RECEIPT))
                .exists();
        assertThat(Files.readString(project.resolve("build/reports/openjmlRacRun/verification.log")))
                .contains("instrumented-main")
                .doesNotContain("ordinary-main");
    }

    private static String application(String marker) {
        return /* language=JAVA */ """
                package example;
                public class Main {
                    public static void main(String[] args) { System.out.println("%s-main"); }
                }
                """.formatted(marker);
    }

    private void installCompilerFixture() throws IOException {
        var distribution = OpenJmlDistribution.forHost();
        var archive = Path.of(
                distribution.downloadUri(project.resolve("mirror").toUri().toString(), OpenJmlDistribution.VERSION));
        Files.createDirectories(archive.getParent());
        var javaHome = Path.of(System.getProperty("java.home")).resolve("bin");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "openjml", /* language="Shell Script" */ """
                    #!/bin/sh
                    set -eu
                    for argument in "$@"; do
                      case "$argument" in @*) argument_file="$argument";; esac
                    done
                    '%s' "$argument_file"
                    if grep -q 'failed-main' src/main/java/example/Main.java 2>/dev/null; then exit 1; fi
                    if grep -q 'interrupted-main' src/main/java/example/Main.java 2>/dev/null; then exit 130; fi
                    """.formatted(shellPath(javaHome.resolve("javac"))));
            entry(zip, "openjml-java", "#!/bin/sh\nexit 1\n");
            entry(zip, "jdk/bin/java", "#!/bin/sh\nexec '" + shellPath(javaHome.resolve("java")) + "' \"$@\"\n");
            entry(zip, "jdk/release", "JAVA_VERSION=\"" + Runtime.version().feature() + "\"\n");
            entry(zip, "specs/java/lang/Object.jml", "");
            var runtime = new ByteArrayOutputStream();
            try (var jar = new JarOutputStream(runtime)) {}
            zip.putNextEntry(new ZipEntry("jmlruntime.jar"));
            runtime.writeTo(zip);
            zip.closeEntry();
        }
        Files.writeString(Path.of(archive + ".sha256"), DistributionConformanceTest.checksum(archive));
    }

    private static String shellPath(Path path) {
        return path.toString().replace("'", "'\\''");
    }

    private static void entry(ZipOutputStream zip, String name, String contents) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(contents.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private Path write(String relative, String content) throws IOException {
        var path = project.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    private GradleRunner runner() {
        var arguments =
                new ArrayList<>(List.of("openjmlRacRun", "--offline", "--configuration-cache", "--max-workers=2"));
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(Path.of(System.getProperty("formalGradleTestKitHome"))
                        .resolve("shared")
                        .toFile())
                .withArguments(arguments);
    }
}
