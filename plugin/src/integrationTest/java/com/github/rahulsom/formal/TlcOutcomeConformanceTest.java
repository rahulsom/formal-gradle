package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.rahulsom.formal.TlcOutcomeState.Expectation;
import com.github.rahulsom.formal.TlcOutcomeState.Phase;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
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

    static List<TlcOutcomeState> decisions() {
        SelfVerification.exports();
        try (var states = TlcOutcomeState.stream()) {
            return states.filter(state -> state.phase() == Phase.DECIDED).toList();
        }
    }

    static Stream<Arguments> outcomes() {
        return decisions().stream()
                .map(state -> Arguments.of(state.expectation(), state.exitCode(), state.report(), state.accepted()));
    }

    @ParameterizedTest(name = "{0}, exit {1}, report {2}: accepted={3}")
    @MethodSource("outcomes")
    void matchesModelDecision(Expectation expectation, int exitCode, String report, boolean accepted) {
        var scenario = new TlcScenario(
                Path.of("Scenario.cfg"), Path.of("Scenario.tla"), expectation == Expectation.ORDINARY ? "" : "Safe");
        assertEquals(accepted, scenario.accepts(exitCode, REPORTS.get(report)));
    }

    @Test
    void coversEveryInputCombinationAndBothSupportedViolationMessages() {
        var states = decisions();
        assertEquals(48, states.size());
        var inputs = states.stream()
                .map(state -> List.of(state.expectation(), state.exitCode(), state.report()))
                .collect(Collectors.toSet());
        assertEquals(48, inputs.size());
        assertEquals(
                Set.of(Expectation.ORDINARY, Expectation.COUNTEREXAMPLE), values(states, TlcOutcomeState::expectation));
        assertEquals(Set.of(0, 1, 12, 255), values(states, TlcOutcomeState::exitCode));
        assertEquals(REPORTS.keySet(), values(states, TlcOutcomeState::report));
        assertEquals(3, states.stream().filter(TlcOutcomeState::accepted).count());
    }

    private static <T> Set<T> values(List<TlcOutcomeState> states, Function<TlcOutcomeState, T> accessor) {
        return states.stream().map(accessor).collect(Collectors.toSet());
    }
}
