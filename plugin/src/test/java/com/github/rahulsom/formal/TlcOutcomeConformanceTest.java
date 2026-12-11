package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.rahulsom.formal.support.TlcStates;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class TlcOutcomeConformanceTest {
    private static final Map<String, String> REPORTS = Map.of(
            "empty", "Parsing finished\n",
            "complete", "Model checking completed. No error has been found.\n",
            "expected", "Invariant Safe is violated.\n",
            "initial", "Invariant Safe is violated by the initial state:\n",
            "other", "Invariant Other is violated.\n",
            "similar", "Invariant SafeOther is violated.\n");

    static List<Map<String, String>> decisions() {
        var directory = Path.of(System.getProperty("formal.tlaplus.exportDirectory"));
        return TlcStates.read(
                        directory.resolve("TlcOutcome.states.dump"),
                        List.of("expectation", "exitCode", "report", "phase", "accepted"))
                .stream()
                .filter(state -> state.get("phase").equals("decided"))
                .toList();
    }

    static Stream<Arguments> outcomes() {
        return decisions().stream()
                .map(state -> Arguments.of(
                        state.get("expectation"),
                        Integer.parseInt(state.get("exitCode")),
                        state.get("report"),
                        state.get("accepted").equals("TRUE")));
    }

    @ParameterizedTest(name = "{0}, exit {1}, report {2}: accepted={3}")
    @MethodSource("outcomes")
    void matchesModelDecision(String expectation, int exitCode, String report, boolean accepted) {
        var scenario = new TlcScenario(
                Path.of("Scenario.cfg"), Path.of("Scenario.tla"), expectation.equals("ordinary") ? "" : "Safe");
        assertEquals(accepted, scenario.accepts(exitCode, REPORTS.get(report)));
    }

    @Test
    void coversEveryInputCombinationAndBothSupportedViolationMessages() {
        var states = decisions();
        assertEquals(48, states.size());
        var inputs = states.stream()
                .map(state -> List.of(state.get("expectation"), state.get("exitCode"), state.get("report")))
                .collect(Collectors.toSet());
        assertEquals(48, inputs.size());
        assertEquals(Set.of("ordinary", "counterexample"), values(states, "expectation"));
        assertEquals(Set.of("0", "1", "12", "255"), values(states, "exitCode"));
        assertEquals(REPORTS.keySet(), values(states, "report"));
        assertEquals(
                3,
                states.stream()
                        .filter(state -> state.get("accepted").equals("TRUE"))
                        .count());
    }

    private static Set<String> values(List<Map<String, String>> states, String name) {
        return states.stream().map(state -> state.get(name)).collect(Collectors.toSet());
    }
}
