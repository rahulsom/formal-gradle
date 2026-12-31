package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;

import io.github.rahulsom.formal.support.StateTable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
            entry(zip, "lean/bin/lean", /* language="Shell Script" */ """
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
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "lean-fixture"
            """);
        try (var build = getClass().getResourceAsStream("/examples/tutorial-lean.gradle.kts")) {
            write(
                    "build.gradle.kts",
                    new String(Objects.requireNonNull(build).readAllBytes(), StandardCharsets.UTF_8)
                            .replace(" version \"VERSION\"", "")
                            .replace("repository()", "repository(\"%s\")".formatted(mirror.toUri())));
        }
        write("gradle.properties", "formal.lean.version=4.36.0\n");
        write("src/main/lean/Alpha.lean", "def alpha : True := trivial\n");
        write("src/main/lean/Proof.lean", "import Alpha\nexample : True := alpha\n");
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

        var sorry = write("src/main/lean/Sorry.lean", "example : False := by sorry\n");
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
    void checksTheDiscountProofAndReplaysLeanGeneratedCasesInJUnit() throws IOException {
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "lean-discount-tutorial"
            """);
        var build = resource("/examples/tutorial-lean.gradle.kts")
                .replace(" version \"VERSION\"", "")
                .replace("plugins {", "plugins {\n    java");
        write(
                "build.gradle.kts",
                build + resource("/examples/tutorial-lean-conformance.gradle.kts") + checkoutSupportLibrary());

        writeTutorialModule("Discount.lean");
        var proof = writeTutorialModule("DiscountProof.lean");
        var completeProof = Files.readString(proof);
        var environment = new HashMap<>(System.getenv());
        environment.remove("LEAN_PATH");
        var modelCheck = runner(environment, List.of("leanCheck", "--configuration-cache", "--max-workers=2"));
        assertThat(modelCheck.build().task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);

        Files.writeString(proof, completeProof.replace("simp [discountCents]", "sorry"));
        assertThat(modelCheck.buildAndFail().task(":leanCheck").getOutcome()).isEqualTo(FAILED);
        assertThat(project.resolve("build/reports/lean/DiscountProof.lean/verification.log"))
                .content()
                .contains("declaration uses", "sorry");
        Files.writeString(proof, completeProof);

        var cases = writeTutorialModule("DiscountCases.lean");
        var bindings = resource("/verifiers/lean/DiscountCaseBindings.lean");
        Files.writeString(cases, bindings + "\n" + Files.readString(cases));
        var implementation =
                write("src/main/java/sample/DiscountPolicy.java", resource("/verifiers/lean/DiscountPolicy.java"));
        write(
                "src/test/java/sample/DiscountConformanceTest.java",
                resource("/verifiers/lean/DiscountConformanceTest.java"));
        var test = runner(environment, List.of("test", "--configuration-cache", "--max-workers=2"));
        var passing = test.build();
        assertThat(passing.task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(passing.task(":generateLeanBindings").getOutcome()).isEqualTo(SUCCESS);
        assertThat(passing.task(":compileTestJava").getOutcome()).isEqualTo(SUCCESS);
        assertThat(passing.task(":test").getOutcome()).isEqualTo(SUCCESS);
        assertThat(project.resolve("build/generated/sources/lean/test/java/sample/DiscountCase.java"))
                .content()
                .contains(
                        "record DiscountCase(int subtotalCents, boolean member, int discountCents)",
                        "StateTable.stream(\"lean\", \"DiscountCases.lean\"");
        assertThat(Files.readAllLines(project.resolve("build/reports/lean/DiscountCases.lean/verification.log")))
                .hasSize(17)
                .contains("4999\tTRUE\t0", "5000\tTRUE\t500", "14999\tTRUE\t1499", "15010\tTRUE\t1500");
        var junitReport = project.resolve("build/test-results/test/TEST-sample.DiscountConformanceTest.xml");
        assertThat(junitReport).content().contains("tests=\"1\"", "failures=\"0\"");

        var correctCases = Files.readString(cases);
        Files.writeString(cases, correctCases.replace("{discountCents subtotalCents member}", "0"));
        var changedCases = test.buildAndFail();
        assertThat(changedCases.task(":generateLeanBindings").getOutcome()).isEqualTo(SUCCESS);
        assertThat(changedCases.task(":test").getOutcome()).isEqualTo(FAILED);
        assertThat(junitReport).content().contains("expected: &lt;0&gt; but was: &lt;500&gt;");
        Files.writeString(cases, correctCases);

        var correctImplementation = Files.readString(implementation);
        Files.writeString(
                implementation, correctImplementation.replace("subtotalCents < 5_000", "subtotalCents <= 5_000"));
        var failing = test.buildAndFail();
        assertThat(failing.task(":leanCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(failing.task(":test").getOutcome()).isEqualTo(FAILED);
        assertThat(junitReport).content().contains("failures=\"1\"", "expected: &lt;500&gt; but was: &lt;0&gt;");

        Files.writeString(implementation, correctImplementation);
        assertThat(test.build().task(":test").getOutcome()).isEqualTo(SUCCESS);
    }

    @Test
    void discoversSiblingLeanBindingsAndRemovesStaleSources() throws IOException {
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "lean-bindings"
            """);
        write("build.gradle.kts", /* language=kotlin */ """
                plugins {
                    id("io.github.rahulsom.formal.lean")
                    java
                }
                lean {
                    bindingPackage.set("sample")
                    commandLine.set(listOf("cat"))
                    excludes.add("Excluded.lean")
                }
                """ + checkoutSupportLibrary());
        var source = write("src/main/lean/examples/Example.lean", "input\tvalue\ntrue\t1\n");
        write("src/main/lean/Proof.lean", "Proof completed.\n");
        write("src/main/lean/Excluded.lean", "Excluded output.\n");
        write("src/main/lean/Excluded.bindings", "value int\n");
        write("src/main/lean/Orphan.bindings", "value int\n");
        var environment = new HashMap<>(System.getenv());
        var compile = runner(environment, "compileTestJava");
        var withoutBindings = compile.build();
        assertThat(withoutBindings.task(":leanCheck")).isNull();
        assertThat(withoutBindings.task(":generateLeanBindings").getOutcome()).isEqualTo(NO_SOURCE);

        var schema = write("src/main/lean/examples/Example.bindings", "value int\n");
        var compiled = compile.build();
        assertThat(compiled.task(":generateLeanBindings").getOutcome()).isIn(SUCCESS, FROM_CACHE);
        assertThat(compiled.task(":compileTestJava").getOutcome()).isIn(SUCCESS, FROM_CACHE);
        var generated = project.resolve("build/generated/sources/lean/test/java/sample/ExampleState.java");
        assertThat(generated).content().contains("record ExampleState(int value)");

        assertThat(compile.build().getOutput()).contains("Reusing configuration cache.");

        Files.writeString(schema, "missing int\n");
        assertThat(runner(environment, "generateLeanBindings").buildAndFail().getOutput())
                .contains("Invalid model columns: [input, value]; expected [missing]");
        Files.writeString(schema, "value int\n");

        Files.writeString(source, "");
        assertThat(runner(environment, "generateLeanBindings").buildAndFail().getOutput())
                .contains("No case data in the Lean report for examples/Example.lean");

        Files.delete(schema);
        var removed = compile.build();
        assertThat(removed.task(":leanCheck")).isNull();
        assertThat(removed.task(":generateLeanBindings").getOutcome()).isIn(SUCCESS, NO_SOURCE);
        assertThat(generated).doesNotExist();
        assertThat(compile.build().task(":generateLeanBindings").getOutcome()).isEqualTo(NO_SOURCE);
    }

    @Test
    void usesConfiguredLeanVersionForAFileDependency() throws IOException {
        var distribution = LeanDistribution.forHost();
        var archive = project.resolve("lean.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            entry(zip, "lean/bin/lean", /* language="Shell Script" */ """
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
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "lean-file-dependency"
            """);
        write("build.gradle.kts", /* language=kotlin */ """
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
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "lean-fixture"
            """);
        write("build.gradle.kts", /* language=kotlin */ """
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
        return write("src/main/lean/" + name, resource("/verifiers/lean/" + name));
    }

    private static String checkoutSupportLibrary() {
        var support = StateTable.class.getProtectionDomain().getCodeSource().getLocation();
        return /* language=kotlin */ """

                configurations.named("formalVerificationSupport") { dependencies.clear() }
                dependencies { testImplementation(files(uri("%s"))) }
                """.formatted(support);
    }

    private String resource(String name) throws IOException {
        try (var stream = getClass().getResourceAsStream(name)) {
            return new String(Objects.requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private GradleRunner runner(HashMap<String, String> environment) {
        return runner(environment, "leanCheck");
    }

    private GradleRunner runner(HashMap<String, String> environment, String task) {
        return runner(
                environment, List.of(task, "--offline", "--build-cache", "--configuration-cache", "--max-workers=2"));
    }

    private GradleRunner runner(HashMap<String, String> environment, List<String> arguments) {
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(
                        Path.of(System.getProperty("formalGradleTestKitHome")).toFile())
                .withArguments(arguments)
                .withEnvironment(environment);
    }
}
