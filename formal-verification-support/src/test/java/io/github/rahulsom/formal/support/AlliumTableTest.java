package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThat(new AlliumTable(ast(), plan()).verifyAndExport(output, "")).isEqualTo(2);
        assertThat(Files.readAllLines(output)).isEqualTo(List.of("veto\tpassed", "FALSE\tTRUE", "TRUE\tFALSE"));
        var unreachable = new ArrayList<>(plan());
        unreachable.add("witness Unsafe veto=true,passed=true");
        assertThatThrownBy(() -> new AlliumTable(ast(), unreachable).verifyAndExport(output, ""))
                .isInstanceOf(IllegalStateException.class);
        assertThat(output)
                .as("A rejected export must not expose stale or partial cases")
                .doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"coverage", "witness", "counterexample", "evaluation"})
    void failedExportsLeaveNoPublishedTable(String failure) throws Exception {
        var output = directory.resolve("cases.tsv");
        Files.writeString(output, "old successful export\n");
        var export = new ArrayList<>(plan());
        var model = ast();
        switch (failure) {
            case "coverage" -> export.add("coverage require_veto");
            case "witness" -> export.add("witness Impossible veto=true,passed=true");
            case "evaluation" -> {
                var entity = AlliumTable.map(
                        AlliumTable.map(declarations(model).get(1)).get("Block"));
                for (var item : AlliumTable.list(entity.get("items"))) {
                    var assignment =
                            AlliumTable.map(AlliumTable.map(item).get("kind")).get("Assignment");
                    if (assignment instanceof Map<?, ?> field
                            && AlliumTable.map(field.get("name")).get("name").equals("author")) {
                        AlliumTable.map(assignment).put("value", Map.of("Call", Map.of("function", "unsupported")));
                    }
                }
                export.add("output author author");
            }
            default -> {}
        }
        assertThatThrownBy(() -> new AlliumTable(model, export)
                        .verifyAndExport(output, failure.equals("counterexample") ? "Veto" : ""))
                .isInstanceOf(RuntimeException.class);
        assertThat(output).doesNotExist();
        try (var files = Files.list(directory)) {
            assertThat(files.noneMatch(file -> file.toString().endsWith(".tmp")))
                    .isTrue();
        }
    }

    @Test
    void exportsConcreteFixturesFromConditionalStringAndListExpressions() throws Exception {
        var export = new ArrayList<>(plan());
        export.addAll(
                List.of("output author author", "output files files", "output branch branch", "output goFix go_fix"));
        var output = directory.resolve("fixtures.tsv");
        assertThat(new AlliumTable(ast(), export).verifyAndExport(output, "")).isEqualTo(2);
        assertThat(Files.readAllLines(output))
                .isEqualTo(List.of(
                        "veto\tpassed\tauthor\tfiles\tbranch\tgoFix",
                        "FALSE\tTRUE\tbot\t[\"build.gradle\",\"path, with spaces.java\"]\tcampaign-123\tTRUE",
                        "TRUE\tFALSE\thuman\t[\"src/App.java\"]\tcampaign-123\tFALSE"));
    }

    @Test
    void rejectsUnmatchedConditionalsAndInterpolatedStrings() {
        var evaluator = new AlliumTable(ast(), plan());
        assertThatThrownBy(() ->
                        evaluator.eval(Map.of("Conditional", Map.of("branches", List.of())), Map.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evaluator.eval(
                        Map.of("StringLiteral", Map.of("parts", List.of(Map.of("Expression", Map.of())))),
                        Map.of(),
                        Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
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
        assertThat(new AlliumTable(broken, plan()).verifyAndExport(output, "Veto"))
                .isEqualTo(2);
        assertThat(Files.readString(output)).contains("TRUE\tTRUE");
        assertThatThrownBy(() -> new AlliumTable(broken, plan()).verifyAndExport(output, "DifferentInvariant"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AlliumTable(ast(), plan()).verifyAndExport(output, "Veto"))
                .isInstanceOf(IllegalStateException.class);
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
        assertThatThrownBy(() -> new AlliumTable(model, plan()).verifyAndExport(directory.resolve("bad.tsv"), ""))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsUnknownPlanDirectivesAndMissingExpectedInvariants() {
        var invalid = new ArrayList<>(plan());
        invalid.add("typo ignored value");
        assertThatThrownBy(() -> new AlliumTable(ast(), invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> new AlliumTable(ast(), plan()).verifyAndExport(directory.resolve("bad.tsv"), "Missing"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void evaluatesOneSnapshotWhenThereAreNoVaryingInputs() throws Exception {
        var fixed =
                List.of("initial phase inputs", "initial passed false", "initial veto false", "output passed passed");
        assertThat(new AlliumTable(ast(), fixed).verifyAndExport(directory.resolve("fixed.tsv"), ""))
                .isEqualTo(1);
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
        assertThatThrownBy(() -> new AlliumTable(model, plan())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMultipleAstTags() {
        var invalid = Map.of("BoolLiteral", Map.of("value", true), "Ident", Map.of("name", "veto"));
        assertThatThrownBy(() -> new AlliumTable(ast(), plan()).eval(invalid, Map.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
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
        assertThatThrownBy(() -> new AlliumTable(ast(), invalid)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiresMutationsToTargetAReferencedTrueGuard() {
        var table = new AlliumTable(ast(), plan());
        table.requireMutationGuard("require_veto");
        assertThatThrownBy(() -> table.requireMutationGuard("veto")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> table.requireMutationGuard("missing")).isInstanceOf(IllegalArgumentException.class);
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
        assertThatThrownBy(() -> new AlliumTable(model, plan()).requireMutationGuard("unused"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void appliesBooleanMappingsAndRejectsListTransforms() throws Exception {
        var mapped = new ArrayList<>(plan());
        mapped.add("map passed TRUE=yes FALSE=no");
        var output = directory.resolve("mapped.tsv");
        new AlliumTable(ast(), mapped).verifyAndExport(output, "");
        assertThat(Files.readAllLines(output)).isEqualTo(List.of("veto\tpassed", "FALSE\tyes", "TRUE\tno"));
        mapped.add("output files files");
        mapped.add("uppercase files");
        assertThatThrownBy(() -> new AlliumTable(ast(), mapped).verifyAndExport(output, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnsupportedExpressionsInsteadOfGuessingTheirMeaning() {
        assertThatThrownBy(() -> new AlliumTable(ast(), plan())
                        .eval(Map.of("Call", Map.of("function", "arbitrary")), Map.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
