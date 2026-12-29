package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.ToolProvider;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class StateBindingsTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"List", "TlcStates", "StateTable"})
    void rejectsFieldsThatShadowGeneratedHelpers(String name) {
        var failure = catchThrowable(() -> generate(name + " int"));
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(failure.getMessage().contains("Duplicate or reserved field " + name))
                .as(failure::getMessage)
                .isTrue();
    }

    @Test
    void rejectsFieldsThatShadowBindingEnums() {
        var failure = catchThrowable(() -> generate("""
            Phase int
            phase enum Phase READY=ready
            """));
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        assertThat(failure.getMessage().contains("Field Phase conflicts with a binding enum"))
                .as(failure::getMessage)
                .isTrue();
    }

    @Test
    void rejectsRecordNamesThatShadowTheJavaPackage() {
        assertThat(catchThrowable(() -> generate("""
            record java
            phase enum IllegalArgumentException READY=ready
            """)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Reserved record name java");
    }

    @Test
    void rejectsTypesThatShadowTheSupportPackage() {
        assertThat(catchThrowable(() -> generate("record io\nphase enum TlcState READY=ready")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Reserved record name io");
        assertThat(catchThrowable(() -> generate("record TlcState\nphase enum io READY=ready")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate or reserved enum io");
    }

    @ParameterizedTest
    @EnumSource(StateBindings.Format.class)
    void rejectsFieldsThatShadowTheQualifiedSupportReader(StateBindings.Format format) {
        var name = format.reader.getSimpleName();
        assertThat(catchThrowable(() -> generate(format, "record " + name + "\nio int")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Field io is reserved in record " + name);
    }

    @Test
    void rejectsGeneratedTypesThatDisplaceSupportClasses() throws IOException {
        var schema = Files.writeString(directory.resolve("Stock.bindings"), """
            package io.github.rahulsom.formal.support
            record TlcStates
            count int
            """);
        assertThat(catchThrowable(() -> StateBindings.generate(
                        StateBindings.Format.TLC,
                        directory,
                        directory.resolve("generated"),
                        List.of(schema),
                        null,
                        null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(
                        "Generated type io.github.rahulsom.formal.support.TlcStates conflicts with a verifier support class");
    }

    @Test
    void rejectsJavaFieldsInListRecords() {
        assertThat(catchThrowable(() -> generate("record List\njava int")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Field java is reserved in record List");
    }

    @Test
    void separatesTheGeneratedHeaderFromThePackage() throws Exception {
        assertThat(Files.readString(generate("count int")))
                .startsWith("// Generated from verifier sources.\n\npackage sample;\n");
    }

    @Test
    void generatesCaseSelectionWithoutAssigningMeaningToRecordFields() throws Exception {
        var record = generate("done boolean");
        var companion = record.resolveSibling("StockCases.java");
        assertThat(Files.readString(record)).contains("record StockState(boolean done)");
        assertThat(Files.readString(companion)).contains(" matching(").doesNotContain(" all()", " done()");
    }

    @ParameterizedTest
    @ValueSource(strings = {"StockSnapshot", "Stream", "filter"})
    void namesTheTlcRecordAndItsCaseSelectionTypeWhileInferringFields(String name) throws Exception {
        writeTlaModel(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLE count
            TypeOK == count \\in Nat
            ====
            """);
        var defaultRecord = generate("record " + name);
        var record = defaultRecord.resolveSibling(name + ".java");
        var companion = record.resolveSibling("StockCases.java");
        assertThat(defaultRecord).doesNotExist();
        assertThat(record).content().contains("record " + name + "(int count)");
        assertThat(companion).content().contains(name + "::bindState");
        assertCompiles(record, companion);
    }

    @Test
    void compilesEnumMappingsWithNamesThatCouldShadowGeneratedCode() throws Exception {
        var source = generate("phase enum IllegalArgumentException value=ready _value=waiting");
        assertCompiles(source);
    }

    @ParameterizedTest
    @EnumSource(StateBindings.Format.class)
    void compilesEnumsNamedAfterTheStateParameter(StateBindings.Format format) throws Exception {
        Files.writeString(directory.resolve("Stock.export"), "output first first\noutput second second\n");
        var report = Files.createDirectories(directory.resolve("reports/Stock.lean"));
        Files.writeString(report.resolve("verification.log"), "first\tsecond\nready\t[\"ready\"]\n");
        var record = generate(format, """
            first enum state READY=ready
            second enum[] _state READY=ready
            """);
        if (format == StateBindings.Format.TLC) {
            assertCompiles(record, record.resolveSibling("StockCases.java"));
        } else {
            assertCompiles(record);
        }
    }

    @Test
    void compilesBindingsAlongsideRecordsNamedAfterJavaTypes() throws Exception {
        var schemas = new java.util.ArrayList<Path>();
        schemas.add(Files.writeString(directory.resolve("Stock.bindings"), """
            package sample
            label string
            counts int[]
            phase enum Phase READY=ready
            """));
        for (var name : List.of("String", "Integer", "IllegalArgumentException")) {
            schemas.add(Files.writeString(
                    directory.resolve(name + "Schema.bindings"), "package sample\nrecord " + name + "\nvalue int\n"));
        }
        var output = directory.resolve("generated");
        StateBindings.generate(StateBindings.Format.TLC, directory, output, schemas, null, null);
        try (var sources = Files.list(output.resolve("sample"))) {
            assertCompiles(sources.toArray(Path[]::new));
        }
    }

    @Test
    void compilesAComponentNamedAfterTheGeneratedRecord() throws Exception {
        var source = generate("StockState int");
        assertCompiles(source, source.resolveSibling("StockCases.java"));
    }

    private void assertCompiles(Path... sources) throws Exception {
        var classpath = Path.of(TlcStates.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        var compiler = ToolProvider.getSystemJavaCompiler();
        var arguments = new java.util.ArrayList<>(List.of("--release", "17", "-classpath", classpath.toString()));
        for (var source : sources) arguments.add(source.toString());
        assertThat(compiler.run(null, null, null, arguments.toArray(String[]::new)))
                .isEqualTo(0);
    }

    @Test
    void infersTypesFromAnInfixTlcConjunction() throws Exception {
        var model = writeTlaModel(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES ready, count
            TypeOK == ready \\in BOOLEAN /\\ count \\in Nat
            ====
            """);
        var inferred = BindingInference.infer(StateBindings.Format.TLC, model, null);
        assertThat(inferred).isEqualTo(Map.of("ready", "boolean", "count", "int"));
    }

    @Test
    void ignoresLogicalOperatorsInsideTlcStringLiterals() throws Exception {
        var model = writeTlaModel(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES phase, count
            TypeOK == phase \\in {"a=>b", "a<=>b", "a/\\\\b", "a\\\\/b", "a\\\"=>b"}
                      /\\ count \\in Nat
            ====
            """);
        assertThat(BindingInference.infer(StateBindings.Format.TLC, model, null))
                .isEqualTo(Map.of("phase", "string", "count", "int"));
    }

    @Test
    void leavesTypesUnresolvedForAnActualTlcDisjunction() throws Exception {
        var model = writeTlaModel(directory.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES phase, count
            TypeOK == phase \\in {"a"} \\/ count \\in Nat
            ====
            """);
        var inferred = BindingInference.infer(StateBindings.Format.TLC, model, null);
        assertThat(inferred.keySet()).isEqualTo(Set.of("phase", "count"));
        assertThat(inferred.get("phase")).isNull();
        assertThat(inferred.get("count")).isNull();
    }

    @Test
    void leavesAlloyIntegerFixturesUnresolved() throws Exception {
        var model = writeAlloyModel(directory.resolve("Stock.als"), """
            one sig Item {}
            fun count[item: Item]: Int { 1 }
            fun label[item: Item]: String { "one" }
            """);
        var plan = Files.writeString(directory.resolve("Stock.export"), """
            input item Item
            fixture count count item
            fixture label label item
            output total count
            replace count 1 one
            """);
        var inferred = BindingInference.infer(StateBindings.Format.ALLOY, model, plan);
        assertThat(inferred.containsKey("count")).isTrue();
        assertThat(inferred.get("count")).isNull();
        assertThat(inferred.get("label")).isEqualTo("string");
        assertThat(inferred.get("total")).isEqualTo("int");
    }

    private Path generate(String fields) throws Exception {
        return generate(StateBindings.Format.TLC, fields);
    }

    private Path generate(StateBindings.Format format, String fields) throws Exception {
        var schema = Files.writeString(directory.resolve("Stock.bindings"), "package sample\n" + fields + "\n");
        var output = directory.resolve("generated");
        StateBindings.generate(format, directory, output, List.of(schema), null, directory.resolve("reports"));
        return output.resolve("sample/StockState.java");
    }

    private static Path writeTlaModel(Path target, @Language("TLA+") String source) throws IOException {
        return Files.writeString(target, source);
    }

    private static Path writeAlloyModel(Path target, @Language("alloy") String source) throws IOException {
        return Files.writeString(target, source);
    }
}
