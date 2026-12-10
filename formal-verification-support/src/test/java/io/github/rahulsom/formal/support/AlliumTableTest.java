package io.github.rahulsom.formal.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AlliumTableTest {
    @TempDir
    Path directory;

    private static List<String> plan() {
        return List.of(
                "initial phase inputs",
                "initial passed false",
                "input veto veto",
                "output passed passed",
                "coverage passed");
    }

    private static Map<String, Object> ast() {
        try {
            return AlliumCli.readReport(
                    Path.of(AlliumTableTest.class
                            .getResource("/allium/Example.parse.json")
                            .toURI()),
                    0);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void exportsEveryBooleanInputAndRejectsVacuousWitnesses() throws Exception {
        var output = directory.resolve("cases.tsv");
        assertEquals(2, new AlliumTable(ast(), plan()).verifyAndExport(output, ""));
        assertEquals(List.of("veto\tpassed", "FALSE\tTRUE", "TRUE\tFALSE"), Files.readAllLines(output));
        var unreachable = new ArrayList<>(plan());
        unreachable.add("witness Unsafe veto=true,passed=true");
        assertThrows(
                IllegalStateException.class, () -> new AlliumTable(ast(), unreachable).verifyAndExport(output, ""));
    }

    @Test
    void exportsConcreteFixturesFromConditionalStringAndListExpressions() throws Exception {
        var export = new ArrayList<>(plan());
        export.addAll(
                List.of("output author author", "output files files", "output branch branch", "output goFix go_fix"));
        var output = directory.resolve("fixtures.tsv");
        assertEquals(2, new AlliumTable(ast(), export).verifyAndExport(output, ""));
        assertEquals(
                List.of(
                        "veto\tpassed\tauthor\tfiles\tbranch\tgoFix",
                        "FALSE\tTRUE\tbot\t[\"build.gradle\",\"path, with spaces.java\"]\tcampaign-123\tTRUE",
                        "TRUE\tFALSE\thuman\t[\"src/App.java\"]\tcampaign-123\tFALSE"),
                Files.readAllLines(output));
    }

    @Test
    void rejectsUnmatchedConditionalsAndInterpolatedStrings() {
        var evaluator = new AlliumTable(ast(), plan());
        assertThrows(
                IllegalArgumentException.class,
                () -> evaluator.eval(Map.of("Conditional", Map.of("branches", List.of())), Map.of(), Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> evaluator.eval(
                        Map.of("StringLiteral", Map.of("parts", List.of(Map.of("Expression", Map.of())))),
                        Map.of(),
                        Map.of()));
    }

    @Test
    void requiresTheNamedCounterexampleRatherThanAnyViolation() throws Exception {
        var broken = ast();
        var entity = AlliumTable.map(AlliumTable.map(
                        AlliumTable.list(AlliumTable.map(broken.get("module")).get("declarations"))
                                .get(1))
                .get("Block"));
        for (var item : AlliumTable.list(entity.get("items"))) {
            var kind = AlliumTable.map(AlliumTable.map(item).get("kind"));
            if (kind.containsKey("Assignment")) {
                var assignment = AlliumTable.map(kind.get("Assignment"));
                if (AlliumTable.map(assignment.get("name")).get("name").equals("require_veto")) {
                    assignment.put("value", Map.of("BoolLiteral", Map.of("value", false)));
                }
            }
        }
        var output = directory.resolve("witness.tsv");
        assertEquals(2, new AlliumTable(broken, plan()).verifyAndExport(output, "Veto"));
        assertTrue(Files.readString(output).contains("TRUE\tTRUE"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AlliumTable(broken, plan()).verifyAndExport(output, "DifferentInvariant"));
        assertThrows(IllegalStateException.class, () -> new AlliumTable(ast(), plan()).verifyAndExport(output, "Veto"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "overlapping"})
    void rejectsPartialAndNondeterministicRuleSets(String kind) {
        var model = ast();
        var declarations = AlliumTable.list(AlliumTable.map(model.get("module")).get("declarations"));
        if (kind.equals("missing")) {
            declarations.remove(declarations.size() - 1);
        } else {
            declarations.add(declarations.get(declarations.size() - 1));
        }
        assertThrows(
                IllegalStateException.class,
                () -> new AlliumTable(model, plan()).verifyAndExport(directory.resolve("bad.tsv"), ""));
    }

    @Test
    void rejectsUnknownPlanDirectivesAndMissingExpectedInvariants() {
        var invalid = new ArrayList<>(plan());
        invalid.add("typo ignored value");
        assertThrows(IllegalArgumentException.class, () -> new AlliumTable(ast(), invalid));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AlliumTable(ast(), plan()).verifyAndExport(directory.resolve("bad.tsv"), "Missing"));
    }

    @Test
    void evaluatesOneSnapshotWhenThereAreNoVaryingInputs() throws Exception {
        var fixed =
                List.of("initial phase inputs", "initial passed false", "initial veto false", "output passed passed");
        assertEquals(1, new AlliumTable(ast(), fixed).verifyAndExport(directory.resolve("fixed.tsv"), ""));
    }

    private static List<Object> declarations(Map<String, Object> ast) {
        return AlliumTable.list(AlliumTable.map(ast.get("module")).get("declarations"));
    }

    @Test
    void rejectsConflictingEffectsInsteadOfChoosingTheLastAssignment() {
        var model = ast();
        var rule = AlliumTable.map(AlliumTable.map(declarations(model).get(3)).get("Block"));
        var items = AlliumTable.list(rule.get("items"));
        items.add(items.get(items.size() - 1));
        assertThrows(IllegalArgumentException.class, () -> new AlliumTable(model, plan()));
    }

    @Test
    void rejectsMultipleAstTags() {
        var invalid = Map.of("BoolLiteral", Map.of("value", true), "Ident", Map.of("name", "veto"));
        assertThrows(
                IllegalArgumentException.class, () -> new AlliumTable(ast(), plan()).eval(invalid, Map.of(), Map.of()));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "initial phase typo",
                "initial missing false",
                "initial passed typo",
                "initial veto false",
                "input again veto",
                "output passed veto",
                "uppercase missing",
                "map missing true=yes",
                "output unknown missing",
                "witness Missing missing=true"
            })
    void rejectsInvalidPlanReferencesAndTypes(String directive) {
        var invalid = new ArrayList<>(plan());
        invalid.add(directive);
        assertThrows(IllegalArgumentException.class, () -> new AlliumTable(ast(), invalid));
    }

    @Test
    void requiresMutationsToTargetAReferencedTrueGuard() {
        var table = new AlliumTable(ast(), plan());
        table.requireMutationGuard("require_veto");
        assertThrows(IllegalArgumentException.class, () -> table.requireMutationGuard("veto"));
        assertThrows(IllegalArgumentException.class, () -> table.requireMutationGuard("missing"));
        var model = ast();
        var entity = AlliumTable.map(AlliumTable.map(declarations(model).get(1)).get("Block"));
        AlliumTable.list(entity.get("items"))
                .add(Map.of(
                        "kind",
                        Map.of(
                                "Assignment",
                                Map.of(
                                        "name",
                                        Map.of("name", "unused"),
                                        "value",
                                        Map.of("BoolLiteral", Map.of("value", true))))));
        assertThrows(
                IllegalArgumentException.class, () -> new AlliumTable(model, plan()).requireMutationGuard("unused"));
    }

    @Test
    void appliesBooleanMappingsAndRejectsListTransforms() throws Exception {
        var mapped = new ArrayList<>(plan());
        mapped.add("map passed TRUE=yes FALSE=no");
        var output = directory.resolve("mapped.tsv");
        new AlliumTable(ast(), mapped).verifyAndExport(output, "");
        assertEquals(List.of("veto\tpassed", "FALSE\tyes", "TRUE\tno"), Files.readAllLines(output));
        mapped.add("output files files");
        mapped.add("uppercase files");
        assertThrows(IllegalArgumentException.class, () -> new AlliumTable(ast(), mapped).verifyAndExport(output, ""));
    }

    @Test
    void rejectsUnsupportedExpressionsInsteadOfGuessingTheirMeaning() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new AlliumTable(ast(), plan())
                        .eval(Map.of("Call", Map.of("function", "arbitrary")), Map.of(), Map.of()));
    }
}
