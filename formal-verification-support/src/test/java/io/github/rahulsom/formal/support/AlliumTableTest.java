package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AlliumTableTest {
    @TempDir
    Path directory;

    @Test
    void preservesTheCheckedFailureForAMissingExportPlan() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "entity Stock {}\n");
        assertThatThrownBy(() -> AlliumVerifier.verify(
                        directory.resolve("unused"),
                        model,
                        ast(),
                        directory.resolve("reports"),
                        directory.resolve("cases.tsv")))
                .isInstanceOf(NoSuchFileException.class)
                .hasMessageContaining("Stock.export");
    }

    @ParameterizedTest
    @CsvSource({"false,0", "false,2", "true,0", "true,2"})
    void locatesMutationGuardsWithAnInvalidNumberOfAssignments(boolean legacy, int assignments) throws Exception {
        var model = directory.resolve("Stock.allium");
        var inlinePlan =
                plan().stream().map(line -> "-- @formal.export " + line + "\n").collect(Collectors.joining());
        var source = legacy ? directory.resolve("Stock.mutations") : model;
        Files.writeString(
                model,
                (legacy ? "" : "-- @formal.mutation require_veto Invariant\n" + inlinePlan)
                        + "require_veto: true\n".repeat(assignments));
        if (legacy) {
            Files.writeString(directory.resolve("Stock.export"), String.join("\n", plan()));
            Files.writeString(source, "# mutation declarations\nrequire_veto Invariant\n");
        }
        assertThatThrownBy(() -> AlliumVerifier.verify(
                        directory.resolve("unused"),
                        model,
                        ast(),
                        directory.resolve("reports"),
                        directory.resolve("cases.tsv")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContainingAll(source + ":" + (legacy ? 2 : 1), "exactly one true guard");
    }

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

    @ParameterizedTest
    @ValueSource(
            strings = {
                "input bad\tname veto",
                "output bad\tname passed",
                "input bad\rname veto",
                "output bad\nname passed"
            })
    void rejectsTsvDelimitersInExportColumnNames(String declaration) {
        assertThatThrownBy(() -> AlliumTable.exportColumns(List.of(declaration)))
                .hasMessageContainingAll("Export column", "TSV");
    }

    @ParameterizedTest
    @ValueSource(strings = {"input", "output"})
    void locatesInvalidInlineExportColumnNames(String operation) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"), "\n-- @formal.export " + operation + " bad\tname passed\n");
        assertThatThrownBy(() -> AlliumTable.readPlan(ModelDirectives.read(model, "export")))
                .hasMessageContainingAll(model + ":2", "Export column", "TSV");
    }

    @ParameterizedTest
    @ValueSource(strings = {"replace passed TRUE bad\tvalue", "map passed TRUE=bad\tvalue"})
    void rejectsTsvDelimitersInFinalLegacyTransformValues(String transform) {
        var declarations = new ArrayList<>(plan());
        declarations.add(transform);
        assertThatThrownBy(
                        () -> new AlliumTable(ast(), declarations).verifyAndExport(directory.resolve("cases.tsv"), ""))
                .hasMessageContaining("TSV");
    }

    @ParameterizedTest
    @ValueSource(strings = {"map passed TRUE=bad\tvalue", "replace passed TRUE bad\tvalue"})
    void allowsLegacyTransformsToRemoveIntermediateTabs(String transform) throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "entity Stock {}\n");
        var declarations = new ArrayList<>(plan());
        declarations.add(transform);
        declarations.add("replace passed bad\tvalue yes");
        Files.writeString(directory.resolve("Stock.export"), String.join("\n", declarations));
        var output = directory.resolve("cases.tsv");
        assertThat(AlliumVerifier.verify(
                        directory.resolve("unused"), model, ast(), directory.resolve("reports"), output))
                .isEqualTo(2);
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\tyes", "TRUE\tFALSE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\t", "\\n", "\\r"})
    void rejectsTsvDelimitersInExportedModelValues(String escape) throws Exception {
        var fixture = Path.of(
                AlliumTableTest.class.getResource("/allium/Example.parse.json").toURI());
        var parsed = Files.writeString(
                directory.resolve("parse.json"),
                Files.readString(fixture).replace("\"done\"", "\"done" + escape + "\""));
        var declarations = new ArrayList<>(plan());
        declarations.add("output phase phase");
        var table = new AlliumTable(AlliumCli.readReport(parsed, 0), declarations);
        assertThatThrownBy(() -> table.verifyAndExport(directory.resolve("cases.tsv"), ""))
                .hasMessageContainingAll("Export value for phase", "TSV");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\t", "\\n", "\\r"})
    void skipsFormattingSnapshotsThatAreNotCounterexamples(String escape) throws Exception {
        var fixture = Path.of(
                AlliumTableTest.class.getResource("/allium/Example.parse.json").toURI());
        var parsed = Files.writeString(
                directory.resolve("mutated.json"),
                Files.readString(fixture).replace("\"bot\"", "\"bad" + escape + "value\""));
        var model = AlliumCli.readReport(parsed, 0);
        var entity = AlliumTable.map(AlliumTable.map(declarations(model).get(1)).get("Block"));
        for (var item : AlliumTable.list(entity.get("items"))) {
            var assignment = AlliumTable.map(AlliumTable.map(item).get("kind")).get("Assignment");
            if (assignment instanceof Map<?, ?> field
                    && AlliumTable.map(field.get("name")).get("name").equals("require_veto")) {
                AlliumTable.map(assignment).put("value", Map.of("BoolLiteral", Map.of("value", false)));
            }
        }
        var export = new ArrayList<>(plan());
        export.add("output author author");
        var output = directory.resolve("counterexample.tsv");
        assertThat(new AlliumTable(model, export).verifyAndExport(output, "Veto"))
                .isEqualTo(2);
        assertThat(output).content().isEqualTo("veto\tpassed\tauthor\nTRUE\tTRUE\thuman\n");
    }

    @ParameterizedTest
    @CsvSource({"false,invalid", "true,invalid", "false,missing Invariant", "true,missing Invariant"})
    void publishesNoTableWhenMutationVerificationFails(boolean existingOutput, String mutation) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"),
                plan().stream().map(line -> "-- @formal.export " + line + "\n").collect(Collectors.joining())
                        + "-- @formal.mutation " + mutation + "\n");
        var output = directory.resolve("cases.tsv");
        if (existingOutput) Files.writeString(output, "previous table\n");
        assertThatThrownBy(() -> AlliumVerifier.verify(
                        directory.resolve("unused"), model, ast(), directory.resolve("reports"), output))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(model.toString());
        if (existingOutput) assertThat(output).content().isEqualTo("previous table\n");
        else assertThat(output).doesNotExist();
        try (var files = Files.list(directory)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .noneMatch(name -> name.startsWith(".formal-allium-"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Stock.lean", "Stock.als", "Stock.tla", "Stock.ALLIUM", "Stock.model"})
    void verifiesAlliumCommentsAfterCodeRegardlessOfFilename(String filename) throws Exception {
        var model = Files.writeString(
                directory.resolve(filename),
                "entity Stock {}\n"
                        + plan().stream()
                                .map(line -> "-- @formal.export " + line + "\n")
                                .collect(Collectors.joining()));
        var output = directory.resolve("cases.tsv");
        assertThat(AlliumVerifier.verify(
                        directory.resolve("unused"), model, ast(), directory.resolve("reports"), output))
                .isEqualTo(2);
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\tTRUE", "TRUE\tFALSE");
        Files.writeString(model, Files.readString(model) + "-- @formal.mutation invalid\n");
        assertThatThrownBy(() -> AlliumVerifier.verify(
                        directory.resolve("unused"), model, ast(), directory.resolve("reports"), output))
                .hasMessageContainingAll(model.toString(), "Invalid mutation: invalid");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Stock.lean", "Stock.als", "Stock.tla", "Stock.ALLIUM", "Stock.model", "Stock.allium"})
    void preservesHistoricalAlliumSidecarNamesRegardlessOfFilename(String filename) throws Exception {
        var model = Files.writeString(directory.resolve(filename), "entity Stock {}\n");
        var stem = filename.replaceFirst("\\.allium$", "");
        var exports = Files.writeString(directory.resolve(stem + ".export"), String.join("\n", plan()));
        var mutations = Files.writeString(directory.resolve(stem + ".mutations"), "# no mutations\n");
        var warnings = new ArrayList<String>();
        var output = directory.resolve("cases.tsv");
        assertThat(AlliumVerifier.verify(
                        directory.resolve("unused"), model, ast(), directory.resolve("reports"), output, warnings::add))
                .isEqualTo(2);
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\tTRUE", "TRUE\tFALSE");
        assertThat(warnings)
                .hasSize(2)
                .allSatisfy(
                        warning -> assertThat(warning).contains("-- @formal.").doesNotContain("Alloy", "preamble"));
        assertThat(warnings.get(0)).contains(exports.toString());
        assertThat(warnings.get(1)).contains(mutations.toString());
    }

    @Test
    void verifiesWithTheCallersDeclarationsWithoutReadingThemAgain() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "-- original model\n");
        var sidecar = Files.writeString(directory.resolve("Stock.export"), String.join("\n", plan()));
        var declarations = ModelDirectives.readAll(model, Set.of("export", "mutation"));
        Files.writeString(model, "-- @formal.export invalid\n-- @formal.mutation invalid\n");
        Files.delete(sidecar);
        var output = directory.resolve("cases.tsv");
        var warnings = new ArrayList<String>();
        assertThat(AlliumVerifier.verify(
                        directory.resolve("unused"),
                        model,
                        ast(),
                        directory.resolve("reports"),
                        output,
                        declarations.get("export"),
                        declarations.get("mutation"),
                        warnings::add))
                .isEqualTo(2);
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\tTRUE", "TRUE\tFALSE");
        assertThat(warnings).singleElement().asString().contains("Stock.export is deprecated");
    }

    @ParameterizedTest
    @CsvSource({"false,''", "true,''", "false,initial passed false", "true,initial passed false"})
    void rejectsColumnlessPlansAtTheirSource(boolean inline, String plan) throws Exception {
        var model = directory.resolve("Stock.allium");
        var source = inline ? model : directory.resolve("Stock.export");
        Files.writeString(
                source, plan.isEmpty() ? "# no columns\n" : "\n" + (inline ? "-- @formal.export " : "") + plan + "\n");
        assertThatThrownBy(() -> AlliumTable.readPlan(ModelDirectives.read(model, "export")))
                .hasMessageContainingAll(source.toString(), "At least one export column is required");
    }

    @Test
    void evaluatesInlineEnumLiteralsWithSignificantTrailingSpaces() throws Exception {
        var fixture = Path.of(
                AlliumTableTest.class.getResource("/allium/Example.parse.json").toURI());
        var parsed = Files.writeString(
                directory.resolve("parse.json"),
                Files.readString(fixture).replace("\"inputs\"", "\"inputs  \"").replace("\"done\"", "\"done  \""));
        var model = Files.writeString(
                directory.resolve("Stock.allium"),
                "-- @formal.export initial phase inputs  \n"
                        + "-- @formal.export initial passed false\n"
                        + "-- @formal.export input veto veto\n"
                        + "-- @formal.export output passed passed\n"
                        + "-- @formal.export witness Completed phase=done  \n");
        var table = new AlliumTable(
                AlliumCli.readReport(parsed, 0), AlliumTable.readPlan(ModelDirectives.read(model, "export")));
        var output = directory.resolve("cases.tsv");
        assertThat(table.verifyAndExport(output, "")).isEqualTo(2);
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\tTRUE", "TRUE\tFALSE");
    }

    @ParameterizedTest
    @CsvSource({
        "false,input count",
        "true,input count",
        "false,map label missing",
        "true,map label missing",
        "false,replace label old",
        "true,replace label old",
        "false,witness Allowed veto",
        "true,witness Allowed veto",
        "false,witness Allowed =true",
        "true,witness Allowed =true",
        "false,witness Allowed veto=",
        "true,witness Allowed veto="
    })
    void reportsMalformedExportDirectivesAtTheirSourceLine(boolean inline, String directive) throws Exception {
        var model = directory.resolve("Stock.allium");
        var source = inline ? model : directory.resolve("Stock.export");
        Files.writeString(source, "\n" + (inline ? "-- @formal.export " : "") + directive + "\n");
        assertThatThrownBy(() -> AlliumVerifier.verify(
                        directory.resolve("unused"),
                        model,
                        Map.of(),
                        directory.resolve("reports"),
                        directory.resolve("cases.tsv")))
                .hasMessageContaining(source + ":2:");
    }

    @ParameterizedTest
    @CsvSource({
        "false,map missing old=new,Unknown transform column: missing",
        "true,map missing old=new,Unknown transform column: missing",
        "false,replace missing old new,Unknown transform column: missing",
        "true,replace missing old new,Unknown transform column: missing",
        "false,uppercase missing,Unknown transform column: missing",
        "true,uppercase missing,Unknown transform column: missing",
        "false,output label other,Repeated export column: label",
        "true,output label other,Repeated export column: label"
    })
    void reportsInvalidExportReferencesAtTheirSourceLine(boolean inline, String directive, String message)
            throws Exception {
        var model = directory.resolve("Stock.allium");
        var source = inline ? model : directory.resolve("Stock.export");
        var prefix = inline ? "-- @formal.export " : "";
        Files.writeString(source, prefix + "output label field\n\n" + prefix + directive + "\n");
        assertThatThrownBy(() -> AlliumTable.readPlan(ModelDirectives.read(model, "export")))
                .hasMessageContaining(source + ":3: " + message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\"\""})
    void allowsAnEmptyReplacementInSourceAwarePlans(String destination) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"),
                "-- @formal.export " + String.join("\n-- @formal.export ", plan())
                        + "\n-- @formal.export replace passed TRUE " + destination + "\n");
        var export = AlliumTable.readPlan(ModelDirectives.read(model, "export"));
        assertThat(export).endsWith("replace passed TRUE ");
        var output = directory.resolve("cases.tsv");
        assertThat(new AlliumTable(ast(), export).verifyAndExport(output, "")).isEqualTo(2);
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\t", "TRUE\tFALSE");
    }

    @ParameterizedTest
    @CsvSource({"false,quotes", "true,quotes", "false,unicode", "true,unicode"})
    void preservesLiteralTransformValuesWhenMigratedInline(boolean inline, String transform) throws Exception {
        var model = directory.resolve("Stock.allium");
        var declarations = new ArrayList<>(plan());
        declarations.add(
                transform.equals("quotes")
                        ? "replace passed TRUE " + (inline ? "json:\"\\\"\\\"\"" : "\"\"")
                        : "map passed TRUE=value\u2003  ");
        Files.writeString(
                inline ? model : directory.resolve("Stock.export"),
                declarations.stream()
                        .map(line -> (inline ? "-- @formal.export " : "") + line)
                        .collect(Collectors.joining("\n")));
        var table = new AlliumTable(ast(), AlliumTable.readPlan(ModelDirectives.read(model, "export")));
        var output = directory.resolve("cases.tsv");
        assertThat(table.verifyAndExport(output, "")).isEqualTo(2);
        var transformed = transform.equals("quotes") ? "\"\"" : "value\u2003";
        assertThat(Files.readAllLines(output)).containsExactly("veto\tpassed", "FALSE\t" + transformed, "TRUE\tFALSE");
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
