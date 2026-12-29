package sample;

import static org.junit.Assert.assertEquals;

import java.util.Map;
import org.junit.Test;

public class DiscountConformanceTest {
    @Test
    public void matchesDiscountCasesFromLean() {
        try (var cases = DiscountCase.stream()) {
            var rows = cases.toList();
            assertEquals("Cases from Lean", 16, rows.size());
            assertEquals(
                    "Distinct inputs from Lean",
                    16,
                    rows.stream()
                            .map(row -> Map.entry(row.subtotalCents(), row.member()))
                            .distinct()
                            .count());
            for (var row : rows) {
                assertEquals(
                        row.toString(),
                        row.discountCents(),
                        DiscountPolicy.discountCents(row.subtotalCents(), row.member()));
            }
        }
    }
}
