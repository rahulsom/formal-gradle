package com.github.rahulsom.formal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rahulsom.formal.support.StateTable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AlloyVerifierTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(
            strings = {
                "sig A {} assert Unsafe { no A } check Unsafe for 1 expect 0",
                "sig A {} run {} for 1",
                "sig A {}"
            })
    void rejectsUnsafeUnspecifiedOrMissingCommands(String model) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        Files.writeString(models.resolve("Example.als"), model);
        assertThrows(
                Exception.class,
                () -> AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")));
    }

    @Test
    void discoversCommandsAndExportsDecisionsFromAlloyExpressions() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        Files.writeString(models.resolve("Example.als"), """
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
        assertEquals(2, AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")));
        var rows = Files.readAllLines(directory.resolve("cases/Example.states.tsv"));
        assertEquals(3, rows.size());
        assertEquals("flag\tallowed\tauthor\tartifacts", rows.get(0));
        assertTrue(rows.contains("On\tTRUE\tbot\t[\"build.gradle\",\"path, with spaces.java\"]"));
        assertTrue(rows.contains("Off\tFALSE\thuman\t[\"src/App.java\"]"));
        assertTrue(Files.exists(directory.resolve("reports/Example/002-Export.xml")));
    }

    @Test
    void preservesReportsForRepeatedCommandLabelsWhenAnEarlierExpectationFails() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        Files.writeString(models.resolve("Repeated.als"), """
                one sig Item {}
                assert Empty { no Item }
                check Empty for 1 expect 0
                check Empty for 2 expect 1
                """);
        var reports = directory.resolve("reports");
        assertThrows(Exception.class, () -> AlloyVerifier.verify(models, reports, directory.resolve("cases")));
        assertTrue(Files.readString(reports.resolve("Repeated/001-Empty.log")).contains("expected=0"));
        assertTrue(Files.readString(reports.resolve("Repeated/002-Empty.log")).contains("expected=1"));
        assertTrue(Files.exists(reports.resolve("Repeated/001-Empty.xml")));
        assertTrue(Files.exists(reports.resolve("Repeated/002-Empty.xml")));
    }

    @Test
    void resolvesImportedAndOverloadedExportFunctions() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        var helpers = Files.createDirectories(models.resolve("helpers"));
        Files.writeString(helpers.resolve("flags.als"), """
                module helpers/flags
                abstract sig Flag {}
                one sig On, Off extends Flag {}
                pred decision[x: Flag] { x = On }
                pred decision[x, y: Flag] { x = y }
                pred decision[x: String] { some x }
                fun author[x: Flag]: one String { x = On => "bot" else "human" }
                """);
        Files.writeString(models.resolve("Example.als"), """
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
        assertEquals(2, rows.size());
        assertTrue(rows.stream()
                .anyMatch(row ->
                        row.get("allowed").equals("TRUE") && row.get("author").equals("bot")));
        assertTrue(rows.stream()
                .anyMatch(row ->
                        row.get("allowed").equals("FALSE") && row.get("author").equals("human")));
    }

    @Test
    void exportsEscapedStringListsWithoutChangingTheirValues() throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        Files.writeString(models.resolve("Strings.als"), """
                fun values: set String { "a\\\"b" + "c\\\\d" + "line\\nnext" }
                pred Export { some values }
                run Export for 1 expect 1
                """);
        Files.writeString(models.resolve("Strings.export"), "strings values values\n");
        AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases"));
        var rows = StateTable.read(directory.resolve("cases/Strings.states.tsv"), List.of("values"));
        var values = StateTable.stringList(rows.get(0).get("values"));
        assertEquals(List.of("a\"b", "c\\d", "line\nnext"), values);
    }

    @ParameterizedTest
    @ValueSource(strings = {"line\\nnext", "line\tnext"})
    void rejectsScalarFixturesThatWouldBreakTableRows(String literal) throws Exception {
        var models = Files.createDirectory(directory.resolve("models"));
        Files.writeString(
                models.resolve("Strings.als"),
                "fun value: one String { \"" + literal
                        + "\" }\npred Export { some value }\nrun Export for 1 expect 1\n");
        Files.writeString(models.resolve("Strings.export"), "fixture text value\n");
        var error = assertThrows(
                IllegalArgumentException.class,
                () -> AlloyVerifier.verify(models, directory.resolve("reports"), directory.resolve("cases")));
        assertTrue(error.getMessage().contains("tabs or line breaks"), error.getMessage());
    }
}
