package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import org.gradle.api.GradleException;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlapsProvisioningTest {
    @TempDir
    Path project;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provisionsTheCompleteBundleAndReusesItOfflineWithConfigurationCache(boolean symlink) throws IOException {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        var proof = consumer();
        var online = runner().build();
        assertThat(online.task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(online.getOutput()).contains("Verifying TLAPS");
        assertThat(Files.readString(project.resolve("build/reports/tlaps/nested/Proof.tla/verification.log")))
                .contains("All ", " obligations proved.");

        var cached = runner("--offline");
        assertThat(cached.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        var reused = cached.build();
        assertThat(reused.getOutput()).contains("Reusing configuration cache.").doesNotContain("Verifying TLAPS");
        assertThat(reused.task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);

        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile);
        Files.writeString(
                buildFile,
                build
                        + "\nextensions.configure<com.github.rahulsom.formal.TlaPlusExtension>(\"tlaplus\") { tlapsToolSha256.set(\""
                        + "00".repeat(32) + "\") }\n");
        assertThat(cached.buildAndFail().getOutput()).contains("SHA-256 mismatch");
        Files.writeString(buildFile, build);

        // A changed helper must affect the proof even when it isn't selected as a proof target.
        Files.writeString(proof.resolveSibling("Helper.tla"), "---- MODULE Helper ----\nBound == 3\n====\n");
        assertThat(cached.buildAndFail().getOutput()).contains("1 module(s) failed TLAPS proof checking");
        Files.writeString(proof.resolveSibling("Helper.tla"), "---- MODULE Helper ----\nBound == 2\n====\n");

        // Verify the backends too: an intact launcher must not authorize a damaged installation.
        Path backend;
        try (var paths = Files.walk(project.resolve("build/tools/tlaps"))) {
            backend = paths.filter(path -> path.endsWith("backends/bin/z3"))
                    .findFirst()
                    .orElseThrow();
        }
        var outside = Files.writeString(project.resolve("outside-cache"), "external marker");
        if (symlink) {
            Files.delete(backend);
            Files.createSymbolicLink(backend, outside);
        } else {
            // Linux forbids overwriting an executable while a prover still has it open.
            var damaged = Files.writeString(backend.resolveSibling("z3.damaged"), "damaged backend");
            Files.move(damaged, backend, StandardCopyOption.REPLACE_EXISTING);
        }
        assertThat(cached.buildAndFail().getOutput()).contains("No verified TLAPS installation is available offline");
        assertThat(runner().build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.size(backend)).isGreaterThan(100_000);
        assertThat(Files.readString(outside)).isEqualTo("external marker");

        Files.writeString(proof, "---- MODULE Proof ----\nTHEOREM FALSE OBVIOUS\n====\n");
        assertThat(cached.buildAndFail().getOutput()).contains("1 module(s) failed TLAPS proof checking");
    }

    @Test
    void validatesTlaPlusCacheReuseAndKeepsTheVerifiedInstallation() throws Exception {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        var proof = consumer();
        var other = Files.createDirectories(proof.getParent().resolveSibling("other"));
        Files.copy(proof, other.resolve("Proof.tla"));
        Files.writeString(other.resolve("Helper.tla"), "---- MODULE Helper ----\nBound == 3\n====\n");
        createProofManagerMirror();
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(
                buildFile,
                Files.readString(buildFile)
                                .replace(
                                        "tlapsRepository()",
                                        "tlapsRepository(layout.projectDirectory.dir(\"mirror\").asFile.toURI().toString())")
                        + /* language=kotlin */ """

                val overlap = providers.gradleProperty("overlappingOutputs").isPresent
                val proofTarget = providers.gradleProperty("proofTarget").getOrElse("nested")
                tasks.named<com.github.rahulsom.formal.TlapsTask>("tlaps") {
                    modules.setFrom(sourceDirectory.file("$proofTarget/Proof.tla"))
                    if (overlap) reportDirectory.set(sourceDirectory.dir("nested"))
                }
                """);
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """

                buildCache { local { directory = file(".gradle/verification-cache") } }
                """, StandardOpenOption.APPEND);
        var environment = new HashMap<>(System.getenv());
        environment.remove("TLAPM_SMT_SOLVER");
        environment.remove("TLAPM_FLATTEN");

        var check = runner("--offline", "--build-cache").withEnvironment(environment);
        assertThat(check.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        Path receipt;
        try (var paths = Files.walk(project.resolve("build/tools/tlaps"))) {
            receipt = paths.filter(path -> path.endsWith(".verified-sha256"))
                    .findFirst()
                    .orElseThrow();
        }
        var report = project.resolve("build/reports/tlaps/nested/Proof.tla/verification.log");
        Files.delete(report);
        assertThat(check.build().task(":tlaps").getOutcome()).isEqualTo(FROM_CACHE);
        assertThat(receipt).isRegularFile();
        assertThat(Files.readString(report)).contains("solver=bundled");

        var invalid = runner("--offline", "--build-cache", "-PoverlappingOutputs")
                .withEnvironment(environment)
                .buildAndFail();
        assertThat(invalid.getOutput()).contains("sourceDirectory and reportDirectory must not overlap");
        assertThat(proof).isRegularFile();

        var override = new HashMap<>(environment);
        override.put("TLAPM_SMT_SOLVER", "fixture solver override");
        assertThat(check.withEnvironment(override).build().task(":tlaps").getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(check.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("solver=fixture solver override");

        var withoutOverride = runner("--offline", "--no-build-cache").withEnvironment(environment);
        assertThat(withoutOverride.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("solver=bundled");
        assertThat(withoutOverride.build().task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);

        var flatten = new HashMap<>(environment);
        flatten.put("TLAPM_FLATTEN", "");
        assertThat(withoutOverride
                        .withEnvironment(flatten)
                        .build()
                        .task(":tlaps")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("flatten=<>");
        assertThat(withoutOverride
                        .withEnvironment(environment)
                        .build()
                        .task(":tlaps")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("flatten=<unset>");

        var differentTarget =
                runner("--offline", "--no-build-cache", "-PproofTarget=other").withEnvironment(environment);
        assertThat(differentTarget.buildAndFail().getOutput()).contains("proof depends on the other helper");
        assertThat(project.resolve("build/reports/tlaps/other/Proof.tla/verification.log"))
                .isRegularFile();
        assertThat(report).doesNotExist();

        var alias = Files.createDirectories(proof.getParent().resolveSibling("alias"))
                .resolve("Proof.tla");
        var validTarget = Path.of("..", "nested", "Proof.tla");
        var failingTarget = Path.of("..", "other", "Proof.tla");
        Files.createSymbolicLink(alias, validTarget);
        var aliased =
                runner("--offline", "--build-cache", "-PproofTarget=alias").withEnvironment(environment);
        assertThat(aliased.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(aliased.build().task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);
        Files.delete(alias);
        Files.createSymbolicLink(alias, failingTarget);
        assertThat(aliased.buildAndFail().getOutput()).contains("proof depends on the other helper");

        Files.delete(alias);
        Files.createSymbolicLink(alias, validTarget);
        assertThat(aliased.build().task(":tlaps").getOutcome()).isEqualTo(FROM_CACHE);
        Files.delete(report);
        Files.delete(alias);
        Files.createSymbolicLink(alias, failingTarget);
        assertThat(aliased.buildAndFail().getOutput()).contains("proof depends on the other helper");
    }

    private void createProofManagerMirror() throws Exception {
        var bundle = project.resolve("bundle");
        for (var path : List.of(
                "tlapm/lib/tlapm/stdlib/TLAPS.tla",
                "tlapm/lib/tlapm/backends/bin/z3",
                "tlapm/lib/tlapm/backends/bin/ls4",
                "tlapm/lib/tlapm/backends/bin/ptl_to_trp")) {
            var file = bundle.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "");
        }
        var executable = bundle.resolve("tlapm/bin/tlapm");
        Files.createDirectories(executable.getParent());
        Files.writeString(executable, /* language="Shell Script" */ """
                #!/bin/sh
                printf 'solver=%s\\n' "${TLAPM_SMT_SOLVER-bundled}"
                printf 'flatten=<%s>\\n' "${TLAPM_FLATTEN-unset}"
                if grep -q '^Bound == 3$' Helper.tla; then
                    echo "proof depends on the other helper"
                    exit 1
                fi
                """);
        assertThat(executable.toFile().setExecutable(true)).isTrue();
        var version = TlapsDistribution.VERSION;
        var mirror = Files.createDirectories(project.resolve("mirror").resolve(version));
        var archive = mirror.resolve(
                "tlapm-" + version + "-" + TlapsDistribution.forHost().classifier() + ".tar.gz");
        var tar = new ProcessBuilder("tar", "-czf", archive.toString(), "-C", bundle.toString(), "tlapm")
                .redirectErrorStream(true)
                .start();
        var output = new String(tar.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(tar.waitFor()).as(output).isZero();
        var digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive));
        Files.writeString(
                archive.resolveSibling(archive.getFileName() + ".sha256"),
                HexFormat.of().formatHex(digest));
    }

    private static boolean hasBundledDistribution() {
        try {
            TlapsDistribution.forHost();
            return true;
        } catch (GradleException unsupported) {
            return false;
        }
    }

    @Test
    void skipsDistributionResolutionWithoutProofSources() throws IOException {
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """
            rootProject.name = "no-proofs"
            """);
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                """);
        assertThat(runner("--offline").build().task(":tlaps").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(Files.exists(project.resolve("build/tools/tlaps"))).isFalse();
    }

    private Path consumer() throws IOException {
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """
            rootProject.name = "tlaps-provisioning"
            """);
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                extensions.configure<com.github.rahulsom.formal.TlaPlusExtension>("tlaplus") {
                    tlapsRepository()
                }
                tasks.named<com.github.rahulsom.formal.TlapsTask>("tlaps") {
                    sourceDirectory.set(layout.projectDirectory.dir("proof sources"))
                    modules.setFrom(sourceDirectory.map { it.asFileTree.matching { include("**/Proof.tla") } })
                }
                """);
        var sources = Files.createDirectories(project.resolve("proof sources/nested"));
        Files.writeString(sources.resolve("Helper.tla"), "---- MODULE Helper ----\nBound == 2\n====\n");
        return Files.writeString(sources.resolve("Proof.tla"), /* language=TLA+ */ """
                ---- MODULE Proof ----
                EXTENDS Naturals, TLAPS, Helper
                THEOREM Arithmetic == Bound + 1 = 3
                    BY SMT DEF Bound
                THEOREM Temporal == []TRUE
                    BY PTL
                ====
                """);
    }

    private GradleRunner runner(String... extra) {
        var arguments =
                new ArrayList<>(List.of("tlaps", "--configuration-cache", "--console=plain", "--max-workers=2"));
        arguments.addAll(List.of(extra));
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(Path.of(System.getProperty("formalGradleTestKitHome"))
                        .resolve("tlaps")
                        .toFile())
                .withArguments(arguments);
    }
}
