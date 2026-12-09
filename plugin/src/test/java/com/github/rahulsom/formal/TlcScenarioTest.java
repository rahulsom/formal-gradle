package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TlcScenarioTest {
    @TempDir
    Path root;

    @Test
    void resolvesNestedScenariosAndRequiresTheNamedViolation() throws Exception {
        var module = Files.writeString(root.resolve("Warehouse.tla"), "module");
        var group = Files.createDirectories(root.resolve("Warehouse/regressions"));
        var config = Files.writeString(
                group.resolve("Unlocked.counterexample.cfg"), "INVARIANT InventorySafe \\* witness\n");
        var scenario = TlcScenario.from(config);
        assertEquals(module, scenario.module());
        assertTrue(scenario.accepts(12, "Invariant InventorySafe is violated."));
        assertTrue(scenario.accepts(12, "Invariant InventorySafe is violated by the initial state:\n"));
        assertFalse(scenario.accepts(12, "Invariant InventorySafeOther is violated by the initial state:\n"));
        assertFalse(scenario.accepts(12, "Invariant SomethingElse is violated."));
        assertFalse(scenario.accepts(1, "Invariant InventorySafe is violated."));
        assertFalse(scenario.accepts(0, "Model checking completed. No error has been found."));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "INVARIANT A B",
                "INVARIANT First\n  Second",
                "INVARIANT A\n  B\nNEXT Step",
                "INVARIANTS A",
                "INVARIANT A\nINVARIANT B"
            })
    void rejectsAmbiguousCounterexamples(String config) throws Exception {
        var file = Files.writeString(root.resolve("Unsafe.counterexample.cfg"), config);
        assertThrows(IllegalArgumentException.class, () -> TlcScenario.from(file));
    }

    @Test
    void prefersSiblingModulesAndRequiresCompletedSafetyChecks() throws Exception {
        var module = Files.writeString(root.resolve("Store.tla"), "module");
        var nested = Files.createDirectories(root.resolve("Store"));
        var sibling = Files.writeString(nested.resolve("Stock.tla"), "module");
        var config = Files.writeString(nested.resolve("Stock.cfg"), "INVARIANT Safe");
        var scenario = TlcScenario.from(config);
        assertEquals(sibling, scenario.module());
        assertTrue(scenario.accepts(0, "Model checking completed. No error has been found."));
        assertFalse(scenario.accepts(0, "Parsing finished"));
        assertFalse(scenario.accepts(12, "Invariant Safe is violated."));
    }

    @Test
    void ignoresNestedBlockCommentsButPreservesQuotedCommentMarkers() throws Exception {
        var file = Files.writeString(root.resolve("Unsafe.counterexample.cfg"), """
                (*
                INVARIANT Old
                (*
                INVARIANT Nested
                *)
                *)
                \\* (* INVARIANT AlsoOld
                CONSTANT message = "(* keep *)"
                INVARIANT InventorySafe
                """);
        assertEquals("InventorySafe", TlcScenario.from(file).expectedViolation());
    }
}
