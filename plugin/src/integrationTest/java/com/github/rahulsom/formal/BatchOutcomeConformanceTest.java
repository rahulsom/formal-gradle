package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class BatchOutcomeConformanceTest {
    @TempDir
    Path directory;

    static List<Map<String, String>> finished() {
        var exports = SelfVerification.exports();
        return TlcStates.read(
                        exports.resolve("BatchOutcome.states.dump"),
                        List.of("outcomes", "processed", "failures", "phase", "accepted"))
                .stream()
                .filter(state -> state.get("phase").equals("finished"))
                .toList();
    }

    static Stream<Arguments> batches() {
        return finished().stream()
                .map(state -> Arguments.of(
                        TlcStates.stringTuple(state.get("outcomes")),
                        Integer.parseInt(state.get("failures")),
                        state.get("accepted").equals("TRUE")));
    }

    @ParameterizedTest(name = "{0}: failures={1}, accepted={2}")
    @MethodSource("batches")
    void actualTaskMatchesTheModelAndVisitsEverySpecification(List<String> outcomes, int failures, boolean accepted)
            throws Exception {
        directory = directory.toRealPath();
        var project =
                ProjectBuilder.builder().withProjectDir(directory.toFile()).build();
        project.getPluginManager().apply(TlaPlusPlugin.class);
        var extension = project.getExtensions().getByType(VerificationExtension.class);
        var sources = Files.createDirectories(directory.resolve("src/main/tlaplus"));
        for (var i = 0; i < outcomes.size(); i++) {
            var name = "Scenario" + i;
            Files.writeString(sources.resolve(name + ".cfg"), outcomes.get(i));
            if (!outcomes.get(i).equals("missing")) Files.writeString(sources.resolve(name + ".tla"), "fixture");
        }
        var java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java")
                .toString();
        var classpath = Path.of(VerificationProcess.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toString();
        extension.getCommandLine().set(List.of(java, "-cp", classpath, VerificationProcess.class.getName()));
        var task = (VerificationTask) project.getTasks().getByName("tlc");
        if (accepted) {
            assertThatCode(task::verify).doesNotThrowAnyException();
        } else {
            var failure = catchThrowable(task::verify);
            assertThat(failure).isInstanceOf(GradleException.class);
            assertThat(failure.getMessage())
                    .as(failure.getMessage())
                    .startsWith(failures + " specification(s) failed.");
        }
        var reports = task.getReportDirectory().get().getAsFile().toPath();
        for (var i = 0; i < outcomes.size(); i++) {
            var log = Files.readString(reports.resolve("Scenario" + i + ".cfg/verification.log"));
            assertThat(log).contains(outcomes.get(i).equals("missing") ? "Missing TLA+ module" : "fixture executed");
        }
    }

    @Test
    void exportsEveryOrderedPairIncludingFailuresOnEitherSideOfSuccess() {
        var states = finished();
        assertThat(states).hasSize(9);
        var actual = states.stream()
                .map(state -> TlcStates.stringTuple(state.get("outcomes")))
                .collect(Collectors.toSet());
        var outcomes = Set.of("pass", "fail", "missing");
        var expected = outcomes.stream()
                .flatMap(first -> outcomes.stream().map(second -> List.of(first, second)))
                .collect(Collectors.toSet());
        assertThat(actual).isEqualTo(expected);
        assertThat(states).allSatisfy(state -> assertThat(state).containsEntry("processed", "2"));
    }
}
