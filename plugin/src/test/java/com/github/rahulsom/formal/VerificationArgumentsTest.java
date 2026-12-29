package com.github.rahulsom.formal;

import static com.github.rahulsom.formal.VerificationTask.Tool.ALLIUM;
import static com.github.rahulsom.formal.VerificationTask.Tool.ALLOY;
import static com.github.rahulsom.formal.VerificationTask.Tool.LEAN;
import static com.github.rahulsom.formal.VerificationTask.Tool.TLC;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class VerificationArgumentsTest {
    private static final Path SOURCE = Path.of("specs", "nested models");
    private static final Path REPORT = Path.of("build", "reports", "selected model");

    @Test
    void passesTheAlliumSpecificationAsOneArgument() {
        Path specification = SOURCE.resolve("Counter.allium");
        assertThat(VerificationTask.verificationArguments(ALLIUM, specification, REPORT, false))
                .isEqualTo(List.of(specification.toString()));
    }

    @Test
    void directsAlloySolutionsToTheReportDirectory() {
        Path specification = SOURCE.resolve("Counter.als");
        assertThat(VerificationTask.verificationArguments(ALLOY, specification, REPORT, false))
                .isEqualTo(List.of("-o", REPORT.resolve("results").toString(), specification.toString()));
    }

    @Test
    void passesTheLeanSpecificationAsOneArgument() {
        Path specification = SOURCE.resolve("Counter.lean");
        assertThat(VerificationTask.verificationArguments(LEAN, specification, REPORT, false))
                .isEqualTo(List.of(specification.toString()));
    }

    @Test
    void pairsTheTlcConfigurationWithItsSiblingModuleAndSetsTheStateDirectory() {
        Path specification = SOURCE.resolve("Counter.small.cfg");
        assertThat(VerificationTask.tlcModuleFor(specification.toFile()).toPath())
                .isEqualTo(SOURCE.resolve("Counter.small.tla"));
        assertThat(VerificationTask.verificationArguments(TLC, specification, REPORT, false))
                .isEqualTo(List.of(
                        "-metadir",
                        REPORT.resolve("states").toString(),
                        "-config",
                        "Counter.small.cfg",
                        "Counter.small.tla"));
    }

    @Test
    void disablesTraceFilesWhenUsingACustomTlc18Launcher() {
        assertThat(VerificationTask.verificationArguments(TLC, SOURCE.resolve("Counter.cfg"), REPORT, true))
                .isEqualTo(List.of(
                        "-noGenerateSpecTE",
                        "-noGenerateSpecTEBin",
                        "-metadir",
                        REPORT.resolve("states").toString(),
                        "-config",
                        "Counter.cfg",
                        "Counter.tla"));
    }

    @Test
    void disablesGeneratedTraceFilesOnNewerTlcDependencies() {
        assertThat(VerificationTask.usesTlcTraceOptions("1.7.4")).isFalse();
        assertThat(VerificationTask.usesTlcTraceOptions("1.8.0")).isTrue();
        assertThat(VerificationTask.usesTlcTraceOptions("1.10.0")).isTrue();
        assertThat(VerificationTask.usesTlcTraceOptions("2.0.0")).isTrue();
    }
}
