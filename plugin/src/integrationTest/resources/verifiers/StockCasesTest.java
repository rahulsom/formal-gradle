import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Test;
import sample.StockCases;
import sample.StockState;

public class StockCasesTest {
    @Test
    public void replaysCases() {
        try (var original = StockState.stream()) {
            assertTrue(original.count() > 2);
        }
        // tag::export-directory[]
        var directory = Path.of(System.getProperty("formal.tlaplus.exportDirectory"));
        var states = directory.resolve("inventory/Stock.states.dump");
        // end::export-directory[]
        assertTrue(Files.isRegularFile(states));
        // tag::tlc-matching[]
        try (var done = StockCases.matching(state -> state.bool("done")).distinct()) {
            assertEquals(List.of(1, 2), done.map(StockState::count).sorted().toList());
        }
        // end::tlc-matching[]
        // tag::tlc-counterexample[]
        try (var witness = StockState.counterexample("inventory/Stock/Incomplete.counterexample.cfg")) {
            var trace = witness.toList();
            assertEquals(2, trace.size());
            assertEquals(trace.get(0), trace.get(1));
        }
        // end::tlc-counterexample[]
        // tag::tlc-matching-integer[]
        try (var matching = StockCases.matching(state -> !state.bool("done") && state.integer("record") == 2)) {
            assertEquals(List.of(1, 2), matching.map(StockState::count).sorted().toList());
        }
        // end::tlc-matching-integer[]
    }
}
