import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import sample.StockCases;
import sample.StockState;

public class StockCasesTest {
    @Test
    public void replaysCases() {
        try (var original = StockState.stream()) {
            assertThat(original.count()).isGreaterThan(2);
        }
        // tag::export-directory[]
        var directory = Path.of(System.getProperty("formal.tlaplus.exportDirectory"));
        var states = directory.resolve("inventory/Stock.states.dump");
        // end::export-directory[]
        assertThat(states).isRegularFile();
        // tag::tlc-matching[]
        try (var done = StockCases.matching(state -> state.bool("done")).distinct()) {
            assertThat(done.map(StockState::count).sorted()).containsExactly(1, 2);
        }
        // end::tlc-matching[]
        // tag::tlc-counterexample[]
        try (var witness = StockState.counterexample("inventory/Stock/Incomplete.counterexample.cfg")) {
            var trace = witness.toList();
            assertThat(trace).hasSize(2);
            assertThat(trace.get(1)).isEqualTo(trace.get(0));
        }
        // end::tlc-counterexample[]
        // tag::tlc-matching-integer[]
        try (var matching = StockCases.matching(state -> !state.bool("done") && state.integer("record") == 2)) {
            assertThat(matching.map(StockState::count).sorted()).containsExactly(1, 2);
        }
        // end::tlc-matching-integer[]
    }
}
