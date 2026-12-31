package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlaToolsIntegrationTest {
    @TempDir
    Path project;

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void provisionsRealToolsAndChecksPassingAndFailingModulesOffline(String name) throws IOException {
        consumer();
        try (var example = getClass().getResourceAsStream("/examples/quint-apalache.gradle.kts")) {
            append(new String(Objects.requireNonNull(example).readAllBytes(), StandardCharsets.UTF_8));
        }
        append("tlaplus { " + name + "Arguments.set("
                + (name.equals("quint")
                        ? "listOf(\"test\", \"--seed=1\", \"--backend=typescript\")"
                        : "listOf(\"check\", \"--inv=Bounded\", \"--length=2\")")
                + ") }\n");
        var module = write(
                "src/main/tlaplus/" + (name.equals("quint") ? "quint" : "symbolic") + "/nested/Counter."
                        + (name.equals("quint") ? "qnt" : "tla"),
                name.equals("quint") ? /* language=Quint */ """
                module Counter {
                    var n: int
                    action init = n' = 0
                    action step = n' = n + 1
                    run incrementTest = init.then(step).expect(n == 1)
                }
                """ : /* language=TLA+ */ """
                ---- MODULE Counter ----
                EXTENDS Integers
                VARIABLE
                    \\* @type: Int;
                    n
                Init == n = 0
                Next == n' = n + 1
                Bounded == n <= 2
                ====
                """);
        var first = runner(name).build();
        assertThat(first.task(":" + name).getOutcome()).isEqualTo(SUCCESS);
        var log = project.resolve("build/reports/" + name + "/" + (name.equals("quint") ? "quint" : "symbolic")
                + "/nested/" + module.getFileName() + "/verification.log");
        assertThat(Files.readString(log)).isNotBlank();
        var offline = runner(name, "--offline").build();
        assertThat(offline.task(":" + name).getOutcome()).isEqualTo(SUCCESS);
        assertThat(runner(name, "--offline").build().getOutput()).contains("Reusing configuration cache.");
        Files.writeString(
                module,
                Files.readString(module)
                        .replace(
                                name.equals("quint") ? "n == 1" : "n <= 2",
                                name.equals("quint") ? "n == 0" : "n <= 0"));
        assertThat(runner(name, "--offline").buildAndFail().getOutput())
                .contains("1 module(s) failed " + name + " verification");
        Files.writeString(
                module,
                Files.readString(module)
                        .replace(
                                name.equals("quint") ? "n == 0" : "n <= 0",
                                name.equals("quint") ? "n == 1" : "n <= 2"));
        append("tlaplus { " + name + "ToolSha256.set(\"" + "00".repeat(32) + "\") }\n");
        assertThat(runner(name, "--offline").buildAndFail().getOutput()).contains("SHA-256 mismatch");
    }

    @ParameterizedTest
    @ValueSource(strings = {"quint", "apalache"})
    void localLaunchersNeedNoRepositoryAndStillRunAfterHelperEdits(String name) throws IOException {
        consumer();
        var java = Path.of(System.getProperty("java.home"), "bin", "java")
                .toString()
                .replace("\\", "\\\\");
        var launcher = write("Verifier.java", /* language=JAVA */ """
                import java.nio.file.*;
                class Verifier {
                    public static void main(String[] args) throws Exception {
                        if (System.getenv("FORMAL_QUINT_GITHUB_TOKEN") != null || System.getenv("FORMAL_APALACHE_GITHUB_TOKEN") != null) throw new AssertionError("Download credentials reached verifier");
                        var module = Path.of(args[args.length - 1]);
                        if (!Files.isSameFile(Path.of(""), module.getParent())) throw new AssertionError("working directory");
                        System.out.println(String.join(" ", args));
                        if (Files.readString(module.resolveSibling("Helper.txt")).contains("FAIL")) System.exit(9);
                    }
                }
                """);
        append("tlaplus { " + name + "Enabled.set(true); " + name + "CommandLine.set(listOf(\"" + java + "\", \""
                + launcher.toString().replace("\\", "\\\\") + "\")) }\n");
        write("src/main/tlaplus/nested/Counter." + (name.equals("quint") ? "qnt" : "tla"), "fixture");
        var helper = write("src/main/tlaplus/nested/Helper.txt", "PASS");
        var environment = new HashMap<>(System.getenv());
        environment.put("FORMAL_QUINT_GITHUB_TOKEN", "fixture-token");
        environment.put("FORMAL_APALACHE_GITHUB_TOKEN", "fixture-token");
        assertThat(runner("check", "--offline")
                        .withEnvironment(environment)
                        .build()
                        .task(":" + name)
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(runner("check", "--offline").build().getOutput()).contains("Reusing configuration cache.");
        Files.writeString(helper, "FAIL");
        assertThat(runner("check", "--offline").buildAndFail().getOutput())
                .contains("1 module(s) failed " + name + " verification");
    }

    @Test
    void emptySourcesSkipBothToolsWithoutRepositories() throws IOException {
        consumer();
        var result = runner("quint", "apalache", "--offline").build();
        assertThat(result.task(":quint").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(result.task(":apalache").getOutcome()).isEqualTo(NO_SOURCE);
    }

    @Test
    void emptySourcesDoNotResolveAnUnavailableJavaToolchain() throws IOException {
        consumer();
        append(/* language=kotlin */ """
                tlaplus {
                    apalacheJavaLauncher.set(javaToolchains.launcherFor {
                        languageVersion.set(JavaLanguageVersion.of(999))
                    })
                }
                """);
        var first = runner("apalache", "--offline").build();
        assertThat(first.task(":apalache").getOutcome()).isEqualTo(NO_SOURCE);
        var reused = runner("apalache", "--offline").build();
        assertThat(reused.getOutput()).contains("Reusing configuration cache.");
        assertThat(reused.task(":apalache").getOutcome()).isEqualTo(NO_SOURCE);
    }

    private void consumer() throws IOException {
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "tla-tools-consumer"
            """);
        write("build.gradle.kts", /* language=kotlin */ """
            plugins { id("io.github.rahulsom.formal.tlaplus") }
            """);
    }

    private void append(String text) throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), text, StandardOpenOption.APPEND);
    }

    private Path write(String path, String text) throws IOException {
        var file = project.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private GradleRunner runner(String... tasks) {
        var arguments = new ArrayList<>(List.of(tasks));
        arguments.addAll(List.of(
                "--stacktrace",
                "--configuration-cache",
                "--max-workers=2",
                "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_21_X64,JAVA_HOME_21_ARM64"));
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(
                        Path.of(System.getProperty("formalGradleTestKitHome")).toFile())
                .withArguments(arguments);
    }
}
