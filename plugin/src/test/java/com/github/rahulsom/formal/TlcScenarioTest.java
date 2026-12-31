package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThat(scenario.module()).isEqualTo(module);
        assertThat(scenario.accepts(12, "Invariant InventorySafe is violated.")).isTrue();
        assertThat(scenario.accepts(12, "Invariant InventorySafe is violated by the initial state:\n"))
                .isTrue();
        assertThat(scenario.accepts(12, "Invariant InventorySafeOther is violated by the initial state:\n"))
                .isFalse();
        assertThat(scenario.accepts(12, "Invariant SomethingElse is violated.")).isFalse();
        assertThat(scenario.accepts(1, "Invariant InventorySafe is violated.")).isFalse();
        assertThat(scenario.accepts(0, "Model checking completed. No error has been found."))
                .isFalse();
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
        assertThatThrownBy(() -> TlcScenario.from(file)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "ALIAS Projected\n",
                "NEXT Step ALIAS Projected\n",
                "CONSTANT message = ALIAS ALIAS Projected\n",
                "CONSTANT message = {ALIAS} ALIAS Projected\n"
            })
    void rejectsAliasesInWitnessExport(String configuration) throws Exception {
        var file = Files.writeString(root.resolve("Unsafe.counterexample.cfg"), configuration + "INVARIANT Safe\n");
        var scenario = TlcScenario.from(file);
        assertThatThrownBy(scenario::requireUnaliasedTrace)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("without ALIAS")
                .hasMessageContaining(file.toString());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "CONSTANT message = ALIAS",
                "CONSTANT message = {ALIAS, {ALIAS}}",
                "CONSTANT message = [Warehouse] ALIAS",
                "CONSTANT message <- [Warehouse] ALIAS",
                "CONSTANT lookup(ALIAS) = ALIAS",
                "NEXT ALIAS"
            })
    void allowsAliasAsAConfigurationValue(String configuration) throws Exception {
        var file = Files.writeString(root.resolve("Unsafe.counterexample.cfg"), configuration + "\nINVARIANT Safe\n");
        TlcScenario.from(file).requireUnaliasedTrace();
    }

    @Test
    void allowsAliasMentionsInStringsAndComments() throws Exception {
        var file = Files.writeString(root.resolve("Unsafe.counterexample.cfg"), /* language="TLC config" */ """
                CONSTANT message = "escaped \\"ALIAS\\" text"
                (* ALIAS Ignored *)
                \\* ALIAS AlsoIgnored
                INVARIANT Safe
                """);
        TlcScenario.from(file).requireUnaliasedTrace();
    }

    @Test
    void prefersSiblingModulesAndRequiresCompletedSafetyChecks() throws Exception {
        var module = Files.writeString(root.resolve("Store.tla"), "module");
        var nested = Files.createDirectories(root.resolve("Store"));
        var sibling = Files.writeString(nested.resolve("Stock.tla"), "module");
        var config = Files.writeString(nested.resolve("Stock.cfg"), "INVARIANT Safe");
        var scenario = TlcScenario.from(config);
        assertThat(scenario.module()).isEqualTo(sibling);
        assertThat(scenario.accepts(0, "Model checking completed. No error has been found."))
                .isTrue();
        assertThat(scenario.accepts(0, "Parsing finished")).isFalse();
        assertThat(scenario.accepts(12, "Invariant Safe is violated.")).isFalse();
    }

    @Test
    void ignoresNestedBlockCommentsButPreservesQuotedCommentMarkers() throws Exception {
        var file = Files.writeString(root.resolve("Unsafe.counterexample.cfg"), /* language="TLC config" */ """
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
        assertThat(TlcScenario.from(file).expectedViolation()).isEqualTo("InventorySafe");
    }
}
