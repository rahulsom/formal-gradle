package com.github.rahulsom.formal;

import static com.github.rahulsom.formal.VerificationTask.Tool.ALLIUM;
import static com.github.rahulsom.formal.VerificationTask.Tool.ALLOY;
import static com.github.rahulsom.formal.VerificationTask.Tool.TLC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class VerificationArgumentsTest {
    private static final Path SOURCE = Path.of("specs", "nested models");
    private static final Path REPORT = Path.of("build", "reports", "selected model");

    @Test
    void passesTheAlliumSpecificationAsOneArgument() {
        Path specification = SOURCE.resolve("Counter.allium");
        assertEquals(
                List.of(specification.toString()),
                VerificationTask.verificationArguments(ALLIUM, specification, REPORT, false));
    }

    @Test
    void directsAlloySolutionsToTheReportDirectory() {
        Path specification = SOURCE.resolve("Counter.als");
        assertEquals(
                List.of("-o", REPORT.resolve("results").toString(), specification.toString()),
                VerificationTask.verificationArguments(ALLOY, specification, REPORT, false));
    }

    @Test
    void pairsTheTlcConfigurationWithItsSiblingModuleAndSetsTheStateDirectory() {
        Path specification = SOURCE.resolve("Counter.small.cfg");
        assertEquals(
                SOURCE.resolve("Counter.small.tla"),
                VerificationTask.tlcModuleFor(specification.toFile()).toPath());
        assertEquals(
                List.of(
                        "-metadir",
                        REPORT.resolve("states").toString(),
                        "-config",
                        "Counter.small.cfg",
                        "Counter.small.tla"),
                VerificationTask.verificationArguments(TLC, specification, REPORT, false));
    }

    @Test
    void disablesTraceFilesWhenUsingACustomTlc18Launcher() {
        assertEquals(
                List.of(
                        "-noGenerateSpecTE",
                        "-noGenerateSpecTEBin",
                        "-metadir",
                        REPORT.resolve("states").toString(),
                        "-config",
                        "Counter.cfg",
                        "Counter.tla"),
                VerificationTask.verificationArguments(TLC, SOURCE.resolve("Counter.cfg"), REPORT, true));
    }

    @Test
    void disablesGeneratedTraceFilesOnNewerTlcDependencies() {
        assertFalse(VerificationTask.usesTlcTraceOptions("1.7.4"));
        assertTrue(VerificationTask.usesTlcTraceOptions("1.8.0"));
        assertTrue(VerificationTask.usesTlcTraceOptions("1.10.0"));
        assertTrue(VerificationTask.usesTlcTraceOptions("2.0.0"));
    }
}
