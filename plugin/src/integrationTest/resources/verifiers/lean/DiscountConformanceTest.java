package sample;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import org.junit.Test;

public class DiscountConformanceTest {
    @Test
    public void matchesDiscountCasesFromLean() throws IOException {
        var inputs = new HashSet<String>();
        try (var cases = getClass().getResourceAsStream("/discount-cases.tsv")) {
            assertNotNull("Missing Lean-generated discount cases", cases);
            var reader = new BufferedReader(new InputStreamReader(cases, StandardCharsets.UTF_8));
            assertEquals("subtotalCents\tmember\tdiscountCents", reader.readLine());
            for (var row = reader.readLine(); row != null; row = reader.readLine()) {
                var fields = row.split("\t", -1);
                assertEquals("Invalid case " + row, 3, fields.length);
                assertTrue("Invalid membership in " + row, fields[1].equals("true") || fields[1].equals("false"));
                assertTrue("Repeated input in " + row, inputs.add(fields[0] + "\t" + fields[1]));
                int subtotalCents = Integer.parseInt(fields[0]);
                boolean member = Boolean.parseBoolean(fields[1]);
                int expected = Integer.parseInt(fields[2]);
                assertEquals(row, expected, DiscountPolicy.discountCents(subtotalCents, member));
            }
        }
        assertEquals("Distinct inputs from Lean", 16, inputs.size());
    }
}
