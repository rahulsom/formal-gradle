package sample;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

public class DecisionConformanceTest {
    @Test
    public void agreesWithEveryExportedDecision() {
        try (var states = DecisionState.stream()) {
            var rows = states.toList();
            assertThat(rows).hasSize(12);
            for (var state : rows) {
                assertThat(DecisionPolicy.allowed(state.x(), state.y(), state.mode()))
                        .as("decision for %s", state)
                        .isEqualTo(state.allowed());
            }
        }
    }
}
