package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.rahulsom.formal.support.ModelDirectives;
import io.github.rahulsom.formal.support.StateTable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AlloyVerifierTest {
    @Language("alloy")
    private static final String MODEL_WITH_COUNTEREXAMPLE =
            "sig A {} assert Unsafe { no A } check Unsafe for 1 expect 0";

    @Language("alloy")
    private static final String MODEL_WITHOUT_EXPECTATION = "sig A {} run {} for 1";

    @Language("alloy")
    private static final String MODEL_WITHOUT_COMMAND = "sig A {}";

    @TempDir
    Path directory;

    @Test
    void ignoresConflictingExportPlansWhenExportsAreDisabled() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var model = writeAlloyModel(
                models.resolve("Stock.als"),
                "pred Export {}\nrun Export for 1 expect 1\n// @formal.export constant value inline\n");
        Files.writeString(models.resolve("Stock.export"), "constant value legacy\n");
        var reports = directory.resolve("reports");
        var cases = directory.resolve("cases");
        AlloyVerifier.main(
                new String[] {models.toString(), reports.toString(), cases.toString(), model.toString(), "false"});
        assertThat(reports.resolve("Stock/001-Export.log")).content().contains("SAT=1; expected=1");
        assertThat(cases.resolve("Stock.states.tsv")).doesNotExist();
    }

    @ParameterizedTest
    @CsvSource({
        "false,input value Missing",
        "true,input value Missing",
        "false,output value missing",
        "true,output value missing",
        "false,fixture value missing",
        "true,fixture value missing"
    })
    void locatesUnknownDomainsAndCallables(boolean inline, String instruction) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var model = writeAlloyModel(models.resolve("Stock.als"), "pred Export {}\nrun Export for 1 expect 1\n");
        var source = inline ? model : models.resolve("Stock.export");
        if (inline) Files.writeString(model, Files.readString(model) + "// @formal.export " + instruction + "\n");
        else Files.writeString(source, "# export plan\n" + instruction + "\n");
        assertThatThrownBy(() -> AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")))
                .hasMessageContainingAll(
                        source + ":" + (inline ? 3 : 2) + ":", instruction.split(" ")[2]);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsTheSourceLineForAReplaceWithoutAReplacementSeparator(boolean inline) throws Exception {
        var model = directory.resolve("Stock.als");
        var plan = "constant label word\nreplace label old\n";
        var source = inline ? model : directory.resolve("Stock.export");
        Files.writeString(
                source,
                inline
                        ? plan.lines()
                                .map(line -> "// @formal.export " + line + "\n")
                                .collect(Collectors.joining())
                        : plan);
        assertThatThrownBy(() -> AlloyExportPlan.read(ModelDirectives.read(model, "export")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(source + ":2")
                .hasMessageContaining("replacement");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void preservesConstantSpacesAndEmptyReplacements(boolean inline, boolean quoted) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var model = writeAlloyModel(models.resolve("Stock.als"), "pred Export {}\nrun Export for 1 expect 1\n");
        var plan = "constant kept  word  \nconstant empty word\nreplace empty word "
                + (quoted ? "\"\"" : "")
                + "\nconstant inserted ab\nreplace inserted  -\nconstant unicode  a\u2028b\n"
                + "constant literal old\nreplace literal old " + (inline ? "json:\"\\\"\\\"\"" : "\"\"")
                + "\nconstant mapped old\nmap mapped old=value\u2003  \n";
        if (inline) {
            Files.writeString(
                    model,
                    Files.readString(model)
                            + plan.lines()
                                    .map(line -> "// @formal.export " + line + "\n")
                                    .collect(Collectors.joining()));
        } else {
            Files.writeString(models.resolve("Stock.export"), plan);
        }
        AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases"));
        assertThat(Files.readString(directory.resolve("cases/Stock.states.tsv")))
                .isEqualTo(
                        "kept\tempty\tinserted\tunicode\tliteral\tmapped\n word  \t\t-a-b-\t a\u2028b\t\"\"\tvalue\u2003\n");
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void preservesLeadingTabsInMapKeys(boolean inline, boolean extraSpaces) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var model = writeAlloyModel(models.resolve("Stock.als"), "pred Export {}\nrun Export for 1 expect 1\n");
        var plan = "constant value \told\nmap value " + (extraSpaces ? "  " : "") + "\told=ok\n";
        if (inline)
            Files.writeString(
                    model,
                    Files.readString(model)
                            + plan.lines()
                                    .map(line -> "// @formal.export " + line + "\n")
                                    .collect(Collectors.joining()));
        else Files.writeString(models.resolve("Stock.export"), plan);
        AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases"));
        assertThat(directory.resolve("cases/Stock.states.tsv")).content().isEqualTo("value\nok\n");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "fixture value label   flag",
                "fixture value label\tflag",
                "strings value label   flag",
                "strings value label\tflag"
            })
    void normalizesInlineCallableArgumentWhitespace(String instruction) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var model = writeAlloyModel(models.resolve("Stock.als"), """
                abstract sig Flag {}
                one sig On extends Flag {}
                fun label[x: Flag]: one String { "ok" }
                pred Export { some label[On] }
                run Export for 1 expect 1
                // @formal.export input flag Flag
                // @formal.export %s
                """.formatted(instruction));
        assertThat(BindingInference.infer(StateBindings.Format.ALLOY, model))
                .containsEntry("value", instruction.startsWith("strings") ? "string[]" : "string");
        AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases"));
        assertThat(directory.resolve("cases/Stock.states.tsv"))
                .content()
                .isEqualTo("flag\tvalue\nOn\t" + (instruction.startsWith("strings") ? "[\"ok\"]" : "ok") + "\n");
    }

    @Test
    void exportsEveryBooleanAndEnumCombinationExactlyOnce() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Product.als"), """
                abstract sig Flag {}
                one sig On, Off extends Flag {}
                abstract sig Mode {}
                one sig Red, Blue, Green extends Mode {}
                pred allowed[x, y: Flag, m: Mode] {
                    (m = Red implies (x = On and y = On)) and
                    (m = Blue implies (x = On or y = On)) and
                    (m = Green implies (x = On implies y = On))
                }
                pred Export {}
                run Export for 3 expect 1
                """);
        Files.writeString(
                models.resolve("Product.export"),
                "input x Flag\ninput y Flag\ninput mode Mode\noutput allowed allowed\n");
        AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases"));
        var table = directory.resolve("cases/Product.states.tsv");
        assertThat(Files.readAllLines(table).get(0)).isEqualTo("x\ty\tmode\tallowed");
        var rows = StateTable.read(table, List.of("x", "y", "mode", "allowed"));
        var expected = new HashSet<Map<String, String>>();
        for (var x : List.of("On", "Off")) {
            for (var y : List.of("On", "Off")) {
                for (var mode : List.of("Red", "Blue", "Green")) {
                    var allowed = mode.equals("Red")
                            ? x.equals("On") && y.equals("On")
                            : mode.equals("Blue")
                                    ? x.equals("On") || y.equals("On")
                                    : !x.equals("On") || y.equals("On");
                    expected.add(Map.of("x", x, "y", y, "mode", mode, "allowed", allowed ? "TRUE" : "FALSE"));
                }
            }
        }
        assertThat(rows).hasSize(12);
        assertThat(new HashSet<>(rows)).hasSize(12);
        assertThat(new HashSet<>(rows)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pred Other {}\nrun Other for 1 expect 1", "pred Export {}\nrun Export for 1 expect 0"})
    void rejectsExportPlansWithoutOneSatisfiableExportCommand(String commands) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Stock.als"), "// @formal.export constant value ok\n" + commands + "\n");
        assertThatThrownBy(() -> AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")))
                .hasMessageContaining("Export command with expect 1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"constant", "input", "output", "fixture", "strings"})
    void rejectsTsvSeparatorsInLegacyColumnNames(String operation) throws Exception {
        var model = directory.resolve("Stock.als");
        var plan = Files.writeString(directory.resolve("Stock.export"), operation + " first\tlast value\n");
        assertThatThrownBy(() -> AlloyExportPlan.read(ModelDirectives.read(model, "export")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll(plan + ":1:", "tabs or line breaks");
    }

    @ParameterizedTest
    @ValueSource(strings = {"constant value duplicate", "map missing A=B", "map value old=new malformed"})
    void reportsColumnValidationErrorsAtTheirOriginalSourceLine(String directive) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.als"),
                "\n// @formal.export constant value ok\n// @formal.export " + directive + "\n");
        assertThatThrownBy(() -> AlloyExportPlan.read(ModelDirectives.read(model, "export")))
                .hasMessageContaining(model + ":3:");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsSameNamedBatchModelsInSeparateExportDirectories(boolean secondExports) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var first = Files.createDirectory(models.resolve("a")).resolve("Stock.als");
        var second = Files.createDirectory(models.resolve("b")).resolve("Stock.als");
        var commands = "pred Export {}\nrun Export for 1 expect 1\n";
        writeAlloyModel(first, "// @formal.export constant value first\n" + commands);
        writeAlloyModel(second, (secondExports ? "// @formal.export constant value second\n" : "") + commands);
        var cases = Files.createDirectories(directory.resolve("cases/b")).getParent();
        var secondOutput = Files.writeString(cases.resolve("b/Stock.states.tsv"), "old export\n");
        AlloyVerifier.verify(models, directory.resolve("reports"), cases);
        assertThat(cases.resolve("a/Stock.states.tsv")).hasContent("value\nfirst\n");
        if (secondExports) assertThat(secondOutput).hasContent("value\nsecond\n");
        else assertThat(secondOutput).doesNotExist();
    }

    @ParameterizedTest
    @CsvSource({"Stock.als,inline", "Stock.als.v2.als,inline", "Stock.als.v2.als,historical"})
    void namesExportsByRemovingOnlyTheModelExtension(String filename, String representation) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(
                models.resolve(filename),
                (representation.equals("inline") ? "// @formal.export constant value ok\n" : "")
                        + "pred Export {}\nrun Export for 1 expect 1\n");
        if (representation.equals("historical"))
            Files.writeString(models.resolve(filename.replace(".als", ".export")), "constant value ok\n");
        var cases = directory.resolve("cases");
        AlloyVerifier.verify(models, directory.resolve("reports"), cases);
        var stem = filename.substring(0, filename.length() - ".als".length());
        assertThat(cases.resolve(stem + ".states.tsv")).hasContent("value\nok\n");
        var older = filename.replace(".als", ".states.tsv");
        if (!older.equals(stem + ".states.tsv"))
            assertThat(cases.resolve(older)).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "output value missing",
                "constant value ok\nconstant value duplicate",
                "constant value ok\nmap absent x=y",
                "input value Missing",
                "constant value",
                "@formal.export",
                "@formal.bindng value int",
                "mixed"
            })
    void rejectsInvalidPlansWithoutPublishingPartialExports(String plan) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Invalid.als"), "pred Export {}\nrun Export for 1 expect 1\n");
        if (plan.startsWith("@formal.")) {
            Files.writeString(
                    models.resolve("Invalid.als"), "// " + plan + "\npred Export {}\nrun Export for 1 expect 1\n");
        } else if (plan.equals("mixed")) {
            Files.writeString(
                    models.resolve("Invalid.als"),
                    "// @formal.export constant value ok\npred Export {}\nrun Export for 1 expect 1\n");
            Files.writeString(models.resolve("Invalid.export"), "constant value ok");
        } else {
            Files.writeString(models.resolve("Invalid.export"), plan);
        }
        var cases = Files.createDirectory(directory.resolve("cases"));
        var output = Files.writeString(cases.resolve("Invalid.states.tsv"), "old export\n");
        assertThatThrownBy(() -> AlloyVerifier.verify(models, directory.resolve("reports"), cases))
                .isInstanceOf(Exception.class);
        assertThat(output).doesNotExist();
        try (var files = Files.list(cases)) {
            assertThat(files.count()).isEqualTo(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {MODEL_WITH_COUNTEREXAMPLE, MODEL_WITHOUT_EXPECTATION, MODEL_WITHOUT_COMMAND})
    void rejectsUnsafeUnspecifiedOrMissingCommands(@Language("alloy") String model) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Example.als"), model);
        assertThatThrownBy(() -> AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")))
                .isInstanceOf(Exception.class);
    }

    @Test
    void discoversCommandsAndExportsDecisionsFromAlloyExpressions() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Example.als"), """
                abstract sig Flag {}
                one sig On, Off extends Flag {}
                pred decision[x: Flag] { x = On }
                fun author[x: Flag]: one String { x = On => "bot" else "human" }
                fun files[x: Flag]: set String { x = On => "build.gradle" + "path, with spaces.java" else "src/App.java" }
                assert Exclusive { On != Off }
                pred Export { all x: Flag | one author[x] and some files[x] }
                check Exclusive for 1 expect 0
                run Export for 1 expect 1
                """);
        Files.writeString(
                models.resolve("Example.export"),
                "input flag Flag\noutput allowed decision\nfixture author author flag\nstrings artifacts files flag\n");
        assertThat(AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")))
                .isEqualTo(2);
        var rows = Files.readAllLines(directory.resolve("cases/Example.states.tsv"));
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0)).isEqualTo("flag\tallowed\tauthor\tartifacts");
        assertThat(rows).contains("On\tTRUE\tbot\t[\"build.gradle\",\"path, with spaces.java\"]");
        assertThat(rows).contains("Off\tFALSE\thuman\t[\"src/App.java\"]");
        assertThat(directory.resolve("reports/Example/002-Export.xml")).exists();
    }

    @Test
    void preservesReportsForRepeatedCommandLabelsWhenAnEarlierExpectationFails() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Repeated.als"), """
                one sig Item {}
                assert Empty { no Item }
                check Empty for 1 expect 0
                check Empty for 2 expect 1
                """);
        var reports = directory.resolve("reports");
        assertThatThrownBy(() -> AlloyVerifier.verify(models, reports, directory.resolve("cases")))
                .isInstanceOf(Exception.class);
        assertThat(Files.readString(reports.resolve("Repeated/001-Empty.log"))).contains("expected=0");
        assertThat(Files.readString(reports.resolve("Repeated/002-Empty.log"))).contains("expected=1");
        assertThat(reports.resolve("Repeated/001-Empty.xml")).exists();
        assertThat(reports.resolve("Repeated/002-Empty.xml")).exists();
    }

    @Test
    void resolvesImportedAndOverloadedExportFunctions() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var helpers = Files.createDirectories(models.resolve("helpers"));
        writeAlloyModel(helpers.resolve("flags.als"), """
                module helpers/flags
                abstract sig Flag {}
                one sig On, Off extends Flag {}
                pred decision[x: Flag] { x = On }
                pred decision[x, y: Flag] { x = y }
                pred decision[x: String] { some x }
                fun author[x: Flag]: one String { x = On => "bot" else "human" }
                """);
        writeAlloyModel(models.resolve("Example.als"), """
                open helpers/flags as flags
                pred Export { all x: Flag | one flags/author[x] }
                run Export for 1 expect 1
                """);
        Files.writeString(
                models.resolve("Example.export"),
                "input flag flags/Flag\noutput allowed flags/decision\nfixture author flags/author flag\n");
        AlloyVerifier.main(new String[] {
            models.toString(),
            directory.resolve("reports").toString(),
            directory.resolve("cases").toString(),
            models.resolve("Example.als").toString(),
            "true"
        });
        var rows = StateTable.read(directory.resolve("cases/Example.states.tsv"), List.of("allowed", "author"));
        assertThat(rows).hasSize(2);
        assertThat(rows)
                .anySatisfy(
                        row -> assertThat(row).containsEntry("allowed", "TRUE").containsEntry("author", "bot"));
        assertThat(rows)
                .anySatisfy(
                        row -> assertThat(row).containsEntry("allowed", "FALSE").containsEntry("author", "human"));
    }

    @Test
    void exportsEscapedStringListsWithoutChangingTheirValues() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(models.resolve("Strings.als"), """
                fun values: set String { "a\\\"b" + "c\\\\d" + "line\\nnext" }
                pred Export { some values }
                run Export for 1 expect 1
                """);
        Files.writeString(models.resolve("Strings.export"), "strings values values\n");
        AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases"));
        var rows = StateTable.read(directory.resolve("cases/Strings.states.tsv"), List.of("values"));
        var values = StateTable.stringList(rows.get(0).get("values"));
        assertThat(values).isEqualTo(List.of("a\"b", "c\\d", "line\nnext"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"line\\nnext", "line\tnext"})
    void rejectsScalarFixturesThatWouldBreakTableRows(String literal) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        writeAlloyModel(
                models.resolve("Strings.als"),
                "fun value: one String { \"" + literal
                        + "\" }\npred Export { some value }\nrun Export for 1 expect 1\n");
        Files.writeString(models.resolve("Strings.export"), "fixture text value\n");
        var error = catchThrowable(
                () -> AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")));
        assertThat(error).isInstanceOf(IllegalArgumentException.class);
        assertThat(error.getMessage()).as(error.getMessage()).contains("tabs or line breaks");
    }

    private static Path writeAlloyModel(Path target, @Language("alloy") String source) throws IOException {
        return Files.writeString(target, source);
    }
}
