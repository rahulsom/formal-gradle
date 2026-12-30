import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import sample.StockState;

public class StockTest {
    @Test
    public void replaysTypedRows() {
        // tag::binding-stream[]
        try (var states = StockState.stream()) {
            var rows = states.toList();
            assertThat(rows).hasSize(2);
            var first = rows.stream().filter(StockState::accepted).findFirst().orElseThrow();
            assertThat(first.label()).isEqualTo(StockState.Label.FIRST);
            assertThat(first.contents().contains("build.gradle")).isTrue();
            var second =
                    rows.stream().filter(row -> !row.accepted()).findFirst().orElseThrow();
            assertThat(second.label()).isEqualTo(StockState.Label.SECOND);
            assertThat(second.contents()).isEqualTo(List.of("src/App.java"));
        }
        // end::binding-stream[]
    }
}
