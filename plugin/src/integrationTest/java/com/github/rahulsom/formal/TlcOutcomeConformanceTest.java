package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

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
        assertThat(scenario.accepts(exitCode, REPORTS.get(report))).isEqualTo(accepted);
    }

    @Test
    void coversEveryInputCombinationAndBothSupportedViolationMessages() {
        var states = decisions();
        assertThat(states).hasSize(48);
        var inputs = states.stream()
                .map(state -> List.of(state.expectation(), state.exitCode(), state.report()))
                .collect(Collectors.toSet());
        assertThat(inputs).hasSize(48);
        assertThat(values(states, TlcOutcomeState::expectation))
                .isEqualTo(Set.of(Expectation.ORDINARY, Expectation.COUNTEREXAMPLE));
        assertThat(values(states, TlcOutcomeState::exitCode)).isEqualTo(Set.of(0, 1, 12, 255));
        assertThat(values(states, TlcOutcomeState::report)).isEqualTo(REPORTS.keySet());
        assertThat(states.stream().filter(TlcOutcomeState::accepted).count()).isEqualTo(3);
    }

    @Test
    void replaysTheExactCounterexampleThroughGeneratedBindings() {
        SelfVerification.exports();
        try (var witness = TlcOutcomeState.counterexample("TlcOutcome/IgnoreExit.counterexample.cfg")) {
            var states = witness.toList();
            assertThat(states).extracting(TlcOutcomeState::phase).containsExactly(Phase.OBSERVED, Phase.DECIDED);
            assertThat(states).extracting(TlcOutcomeState::accepted).containsExactly(false, true);
            assertThat(states).allSatisfy(state -> {
                assertThat(state.expectation()).isEqualTo(Expectation.ORDINARY);
                assertThat(state.report()).isEqualTo("complete");
                assertThat(state.exitCode()).isNotZero();
            });
        }
    }

    private static <T> Set<T> values(List<TlcOutcomeState> states, Function<TlcOutcomeState, T> accessor) {
        return states.stream().map(accessor).collect(Collectors.toSet());
    }
}
