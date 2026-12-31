package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.LINUX)
class LegacyTlapsProvisioningTest {
    @TempDir
    Path project;

    @Test
    void provisionsThePublishedInstallerAndRejectsFailedAndIncompleteProofs() throws IOException {
        assumeTrue(System.getProperty("os.arch").matches("amd64|x86_64"));
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """
            rootProject.name = "legacy-tlaps"
            """);
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                tlaplus {
                    tlapsRepository()
                    tlapsVersion.set("1.5.0")
                    tlapsIncludes.set(listOf("**/Proof.tla"))
                }
                """);
        var sources = Files.createDirectories(project.resolve("src/main/tlaplus/nested"));
        Files.writeString(sources.resolve("Helper.tla"), "---- MODULE Helper ----\nBound == 2\n====\n");
        var proof = sources.resolve("Proof.tla");
        Files.writeString(proof, /* language=TLA+ */ """
                ---- MODULE Proof ----
                EXTENDS Naturals, TLAPS, Helper
                THEOREM Arithmetic == Bound + 1 = 3
                    BY SMT DEF Bound
                THEOREM Temporal == []TRUE
                    BY PTL
                ====
                """);
        assertThat(runner().build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        var offline = runner("--offline");
        assertThat(offline.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        var reused = offline.build();
        assertThat(reused.getOutput()).contains("Reusing configuration cache");
        assertThat(reused.task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);
        assertThat(sources.resolve(".tlacache")).doesNotExist();
        var reports = project.resolve("build/reports/tlaps/modules/nested/Proof.tla");
        assertThat(project.resolve("build/reports/tlaps/sources/nested/.tlacache/Proof.tlaps"))
                .isDirectory();
        assertThat(Files.readString(reports.resolve("verification.log"))).contains("All 4 obligations proved.");

        for (var body : List.of("THEOREM FALSE BY SMT", "THEOREM TRUE OMITTED", "THEOREM TRUE")) {
            Files.writeString(proof, "---- MODULE Proof ----\nEXTENDS TLAPS\n" + body + "\n====\n");
            assertThat(offline.buildAndFail().getOutput()).contains("1 module(s) failed TLAPS proof checking");
        }
        assertThat(sources.resolve(".tlacache")).doesNotExist();
    }

    private GradleRunner runner(String... extra) {
        var arguments =
                new ArrayList<>(List.of("tlaps", "--configuration-cache", "--console=plain", "--max-workers=2"));
        arguments.addAll(List.of(extra));
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(Path.of(System.getProperty("formalGradleTestKitHome"))
                        .resolve("legacy-tlaps")
                        .toFile())
                .withArguments(arguments);
    }
}
