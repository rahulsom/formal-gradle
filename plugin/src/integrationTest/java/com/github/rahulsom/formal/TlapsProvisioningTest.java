package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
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
        Files.writeString(project.resolve("settings.gradle.kts"), "rootProject.name = \"no-proofs\"\n");
        Files.writeString(project.resolve("build.gradle.kts"), """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                """);
        assertThat(runner("--offline").build().task(":tlaps").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(Files.exists(project.resolve("build/tools/tlaps"))).isFalse();
    }

    private Path consumer() throws IOException {
        Files.writeString(project.resolve("settings.gradle.kts"), "rootProject.name = \"tlaps-provisioning\"\n");
        Files.writeString(project.resolve("build.gradle.kts"), """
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
        return Files.writeString(sources.resolve("Proof.tla"), """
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
