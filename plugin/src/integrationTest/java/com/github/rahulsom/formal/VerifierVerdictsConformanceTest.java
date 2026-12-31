package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.rahulsom.formal.support.StateTable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.inject.Inject;
import org.gradle.process.ExecOperations;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerifierVerdictsConformanceTest {
    @TempDir
    Path project;

    @Test
    void alloySolvesEveryCommandAndExportsOnlyTheSelectedSatisfyingSolution() throws Exception {
        var states = SelfVerification.states(
                "VerifierVerdicts",
                "phase",
                "expected",
                "sat",
                "exportLabel",
                "plan",
                "goodSibling",
                "alloyAccepts",
                "alloyExports");
        var cases = states.stream()
                .filter(state -> state.get("phase").equals("decided"))
                .toList();
        assertThat(cases).hasSize(48);
        int index = 0;
        for (var state : cases) {
            var root = Files.createDirectory(project.resolve("alloy-" + index++));
            var models = Files.createDirectory(root.resolve("models"));
            var label = flag(state, "exportLabel") ? "Export" : "Probe";
            var predicate = state.get("sat").equals("sat") ? "some Item" : "some Item and no Item";
            var expectation = switch (state.get("expected")) {
                case "sat" -> " expect 1";
                case "unsat" -> " expect 0";
                default -> "";
            };
            Files.writeString(models.resolve("Verdict.als"), /* language=alloy */ """
                    sig Item {}
                    pred observed { some Item }
                    pred %s { %s }
                    run %s for 1%s
                    pred Sibling { no Item }
                    run Sibling for 1 expect %d
                    """.formatted(
                            label, predicate, label, expectation, flag(state, "goodSibling") ? 1 : 0));
            if (flag(state, "plan")) Files.writeString(models.resolve("Verdict.export"), "output seen observed\n");

            var reports = root.resolve("reports");
            var output = root.resolve("cases");
            var failure = catchThrowable(() -> AlloyVerifier.verify(models, reports, output));
            assertThat(failure == null).as("%s (%s)", state, failure).isEqualTo(flag(state, "alloyAccepts"));
            var dump = output.resolve("Verdict.states.tsv");
            // The runner writes candidate files into the enclosing task's private staging directory.
            if (failure == null) {
                assertThat(Files.isRegularFile(dump)).as("%s", state).isEqualTo(flag(state, "alloyExports"));
                if (Files.exists(dump)) {
                    assertThat(StateTable.read(dump, List.of("seen"))).containsExactly(Map.of("seen", "TRUE"));
                }
            }
        }
    }

    @Test
    void rejectsAmbiguousExportCommands() throws IOException {
        var models = Files.createDirectory(project.resolve("models"));
        Files.writeString(models.resolve("Ambiguous.als"), /* language=alloy */ """
                sig Item {}
                pred Export { some Item }
                run Export for 1 expect 1
                run Export for 2 expect 1
                """);
        Files.writeString(models.resolve("Ambiguous.export"), "output selected Export\n");
        var cases = project.resolve("cases");
        assertThatThrownBy(() -> AlloyVerifier.verify(models, project.resolve("reports"), cases))
                .hasMessageContaining("Multiple Alloy commands are labeled Export");
        assertThat(cases.resolve("Ambiguous.states.tsv")).doesNotExist();
    }

    @Test
    void legacyTlapsRequiresBothSuccessfulPhasesForTheTargetModule() throws Exception {
        var cases = SelfVerification.states(
                        "VerifierVerdicts", "phase", "summary", "proof", "summaryExit", "proofExit", "tlapsAccepts")
                .stream()
                .filter(state -> state.get("phase").equals("decided"))
                .toList();
        assertThat(cases).hasSize(48);
        var services = ProjectBuilder.builder()
                .withProjectDir(project.toFile())
                .build()
                .getObjects();
        var process = services.newInstance(Execution.class).getExecOperations();
        var launcher = List.of(
                Path.of(System.getProperty("java.home"), "bin", windows() ? "java.exe" : "java")
                        .toString(),
                "-cp",
                Path.of(ProofProcess.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI())
                        .toString(),
                ProofProcess.class.getName());
        int index = 0;
        for (var state : cases) {
            var directory = Files.createDirectory(project.resolve("tlaps-" + index++));
            var module = Files.write(
                    directory.resolve("Target.tla"),
                    List.of(
                            state.get("summary"),
                            state.get("proof"),
                            state.get("summaryExit"),
                            state.get("proofExit")));
            var status = LegacyTlaps.prove(launcher, module, directory, process, directory.resolve("proof.log"));
            assertThat(status == 0).as("%s", state).isEqualTo(flag(state, "tlapsAccepts"));
            assertThat(Files.isRegularFile(directory.resolve("second-pass")))
                    .as("%s", state)
                    .isEqualTo(state.get("summary").equals("target")
                            && state.get("summaryExit").equals("0"));
        }
    }

    private static boolean flag(Map<String, String> state, String name) {
        return state.get(name).equals("TRUE");
    }

    private static boolean windows() {
        return System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    public abstract static class Execution {
        @Inject
        public abstract ExecOperations getExecOperations();
    }

    public static class ProofProcess {
        public static void main(String[] args) throws IOException {
            var module = Path.of(args[args.length - 1]);
            var evidence = Files.readAllLines(module);
            if (Arrays.asList(args).contains("--summary")) {
                var summary = evidence.get(0);
                if (!summary.equals("missing")) {
                    var name = summary.equals("import") ? "Helper" : "Target";
                    System.out.println("---- summary of module \"" + name + "\" ----");
                    System.out.println("  obligations_count = 1");
                    if (summary.equals("incomplete")) System.out.println("  omitted_proofs_count = 1");
                    System.out.println("====");
                }
                System.exit(Integer.parseInt(evidence.get(2)));
            }
            Files.createFile(module.resolveSibling("second-pass"));
            var proof = evidence.get(1);
            if (!proof.equals("missing")) {
                var name = proof.equals("import") ? "Helper" : "Target";
                System.out.println("File \"" + name + ".tla\", line 1, character 1:");
                System.out.println("[INFO]: All 1 obligation proved.");
            }
            System.exit(Integer.parseInt(evidence.get(3)));
        }
    }
}
