package sample;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

public class DiscountConformanceTest {
    @Test
    public void matchesDiscountCasesFromLean() {
        try (var cases = DiscountCase.stream()) {
            var rows = cases.toList();
            assertEquals(16, rows.size(), "Cases from Lean");
            assertEquals(
                    16,
                    rows.stream()
                            .map(row -> Map.entry(row.subtotalCents(), row.member()))
                            .distinct()
                            .count(),
                    "Distinct inputs from Lean");
            for (var row : rows) {
                assertEquals(
                        row.discountCents(),
                        DiscountPolicy.discountCents(row.subtotalCents(), row.member()),
                        row.toString());
            }
        }
    }
}
