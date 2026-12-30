package sample;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

public class CounterConformanceTest {
    @Test
    public void agreesWithTheModelForEveryExportedState() {
        try (var states = CounterState.stream()) {
            var rows = states.toList();
            assertThat(rows).hasSize(2);
            for (var state : rows) {
                assertThat(BinaryCounter.advance(state.n()))
                        .as("next value for %s", state)
                        .isEqualTo((state.n() + 1) % 2);
            }
        }
    }
}
