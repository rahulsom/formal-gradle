package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs({OS.LINUX, OS.MAC})
class LeanIntegrationTest {
    @TempDir
    Path project;

    @Test
    void installsCompleteDistributionAndRerunsForExternalImports() throws IOException {
        var distribution = LeanDistribution.forHost();
        var mirror = project.resolve("mirror");
        var archive = mirror.resolve("v4.36.0").resolve(distribution.fileName("4.36.0"));
        Files.createDirectories(archive.getParent());
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "lean/bin/lean", """
                    #!/bin/sh
                    source=""
                    output=""
                    expect_output=false
                    warning_as_error=false
                    for arg in "$@"; do
                      if [ "$expect_output" = true ]; then output="$arg"; expect_output=false; continue; fi
                      if [ "$arg" = "-o" ]; then expect_output=true; continue; fi
                      if [ "$arg" = "-DwarningAsError=true" ]; then warning_as_error=true; fi
                      source="$arg"
                    done
                    test -f "$(dirname "$0")/../lib/lean/Init.olean" || exit 3
                    found_external=false
                    old_ifs="$IFS"; IFS=:
                    for path in $LEAN_PATH; do
                      if grep -q PASS "$path/External.olean" 2>/dev/null; then found_external=true; fi
                    done
                    IFS="$old_ifs"
                    [ "$found_external" = true ] || exit 4
                    if grep -q sorry "$source" && [ "$warning_as_error" = true ]; then
                      echo "error: declaration uses 'sorry'"
                      exit 1
                    fi
                    if grep -q "import Alpha" "$source"; then
                      found_module=false
                      old_ifs="$IFS"; IFS=:
                      for path in $LEAN_PATH; do
                        if [ -f "$path/Alpha.olean" ]; then found_module=true; fi
                      done
                      IFS="$old_ifs"
                      [ "$found_module" = true ] || exit 5
                    fi
                    if [ -n "$output" ]; then
                      mkdir -p "$(dirname "$output")"
                      printf 'compiled' > "$output"
                    fi
                    echo "Lean fixture verified"
                    """);
            entry(zip, "lean/bin/lake", "#!/bin/sh\nexit 0\n");
            entry(zip, "lean/lib/lean/Init.olean", "standard library");
        }
        write("settings.gradle.kts", "rootProject.name = \"lean-fixture\"\n");
        try (var build = getClass().getResourceAsStream("/examples/tutorial-lean.gradle.kts")) {
            write(
                    "build.gradle.kts",
                    new String(Objects.requireNonNull(build).readAllBytes(), StandardCharsets.UTF_8)
                            .replace(" version \"VERSION\"", "")
                            .replace("repository()", "repository(\"%s\")".formatted(mirror.toUri())));
        }
        write("gradle.properties", "formal.lean.version=4.36.0\n");
        writeTutorialModule("Alpha.lean");
        writeTutorialModule("Proof.lean");
        var external = write("external/External.olean", "PASS");
        var environment = new HashMap<>(System.getenv());
        environment.put("LEAN_PATH", external.getParent().toString());

        var first = runner(environment).build();
        assertThat(first.task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(first.getOutput()).contains("Installing Lean 4.36.0");
        Path launcher;
        try (var paths = Files.walk(project.resolve("build/tools/lean"))) {
            launcher =
                    paths.filter(path -> path.endsWith("bin/lean")).findFirst().orElseThrow();
        }
        assertThat(launcher).isExecutable();
        var root = launcher.getParent().getParent();
        assertThat(root.resolve("bin/lake")).isExecutable();
        assertThat(root.resolve("lib/lean/Init.olean")).hasContent("standard library");

        var dotted = write("src/main/lean/A.B.lean", "example : False := by sorry\n");
        var nested = write("src/main/lean/A/B.lean", "example : True := trivial\n");
        assertThat(runner(environment).buildAndFail().getOutput())
                .contains("Multiple Lean sources map to module A.B", "A.B.lean", "B.lean");
        Files.delete(dotted);
        Files.delete(nested);

        var sorry = writeTutorialModule("Sorry.lean");
        assertThat(runner(environment).buildAndFail().getOutput())
                .contains("declaration uses 'sorry'", "1 specification(s) failed");
        assertThat(project.resolve("build/reports/lean/Sorry.lean/verification.log"))
                .content()
                .contains("declaration uses 'sorry'");
        Files.delete(sorry);
        assertThat(runner(environment, "check").build().task(":leanCheck").getOutcome())
                .isEqualTo(SUCCESS);
        var report = project.resolve("build/reports/lean/Proof.lean/verification.log");
        assertThat(report).hasContent("Lean fixture verified\n");

        var second = runner(environment).build();
        assertThat(second.task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(second.getOutput()).contains("Reusing configuration cache.").doesNotContain("Installing Lean");

        Files.delete(report);
        Files.delete(report.getParent());
        assertThat(runner(environment).build().task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);

        Files.writeString(external, "FAIL");
        assertThat(runner(environment).buildAndFail().getOutput()).contains("specification(s) failed");
        Files.writeString(external, "PASS");
        Files.writeString(root.resolve("lib/lean/Init.olean"), "damaged");
        var repaired = runner(environment).build();
        assertThat(repaired.task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(repaired.getOutput()).contains("Installing Lean 4.36.0");
        assertThat(root.resolve("lib/lean/Init.olean")).hasContent("standard library");
    }

    @Test
    void usesConfiguredLeanVersionForAFileDependency() throws IOException {
        var distribution = LeanDistribution.forHost();
        var archive = project.resolve("lean.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "lean/bin/lean", """
                    #!/bin/sh
                    output=""
                    expect_output=false
                    for arg in "$@"; do
                      if [ "$expect_output" = true ]; then output="$arg"; expect_output=false; continue; fi
                      if [ "$arg" = "-o" ]; then expect_output=true; continue; fi
                    done
                    if [ -n "$output" ]; then
                      mkdir -p "$(dirname "$output")"
                      printf 'compiled' > "$output"
                    fi
                    """);
            entry(zip, "lean/lib/lean/Init.olean", "stdlib");
        }
        write("settings.gradle.kts", "rootProject.name = \"lean-file-dependency\"\n");
        write("build.gradle.kts", """
                plugins { id("io.github.rahulsom.formal.lean") }
                lean { version.set("4.36.0") }
                dependencies { add("leanTool", files("%s")) }
                """.formatted(archive));
        write("src/main/lean/Proof.lean", "example : True := trivial\n");

        assertThat(runner(new HashMap<>(System.getenv()))
                        .build()
                        .task(":leanCheck")
                        .getOutcome())
                .isEqualTo(SUCCESS);
    }

    @Test
    void doesNotPublishAnIncompleteDistribution() throws IOException {
        var distribution = LeanDistribution.forHost();
        var mirror = project.resolve("mirror");
        var archive = mirror.resolve("v4.36.0").resolve(distribution.fileName("4.36.0"));
        Files.createDirectories(archive.getParent());
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "lean/bin/lean", "#!/bin/sh\nexit 0\n");
        }
        write("settings.gradle.kts", "rootProject.name = \"lean-fixture\"\n");
        write("build.gradle.kts", """
                plugins { id("io.github.rahulsom.formal.lean") }
                lean {
                    repository("%s")
                    version.set("4.36.0")
                }
                """.formatted(mirror.toUri()));
        write("src/main/lean/Proof.lean", "example : True := trivial\n");

        assertThat(runner(new HashMap<>(System.getenv())).buildAndFail().getOutput())
                .contains("Incomplete Lean distribution");
        try (var paths = Files.walk(project.resolve("build/tools/lean"))) {
            assertThat(paths.filter(path -> path.endsWith("bin/lean")).toList()).isEmpty();
        }
    }

    private static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private Path write(String name, String content) throws IOException {
        var path = project.resolve(name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    private Path writeTutorialModule(String name) throws IOException {
        try (var module = getClass().getResourceAsStream("/verifiers/lean/" + name)) {
            return write(
                    "src/main/lean/" + name,
                    new String(Objects.requireNonNull(module).readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private GradleRunner runner(HashMap<String, String> environment) {
        return runner(environment, "leanCheck");
    }

    private GradleRunner runner(HashMap<String, String> environment, String task) {
        var arguments = new ArrayList<>(
                List.of(task, "--offline", "--build-cache", "--configuration-cache", "--max-workers=2"));
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(
                        Path.of(System.getProperty("formalGradleTestKitHome")).toFile())
                .withArguments(arguments)
                .withEnvironment(environment);
    }
}
