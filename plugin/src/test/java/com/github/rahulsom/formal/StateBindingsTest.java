package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class StateBindingsTest {
    @TempDir
    Path directory;

    @Test
    void preservesDistinctSchemaSpellingsAndPrimaryReaderSelection() throws Exception {
        var upper = directory.resolve("Stock.bindings");
        Files.writeString(
                directory.resolve("Stock.tla"),
                "\\* @formal.binding package sample\n\\* @formal.binding record StockState\n\\* @formal.binding count int\n");
        var lower = directory.resolve("stock.bindings");
        assumeTrue(!Files.exists(directory.resolve("stock.tla")));
        Files.writeString(
                directory.resolve("stock.tla"),
                "\\* @formal.binding package sample\n\\* @formal.binding record stockState\n\\* @formal.binding count int\n");
        var output = directory.resolve("generated");
        StateBindings.generate(
                StateBindings.Format.TLC,
                directory,
                output,
                List.of(upper, lower),
                null,
                null,
                ignored -> {},
                List.of(upper));
        assertThat(output.resolve("sample/StockState.java")).isRegularFile();
        assertThat(output.resolve("sample/stockState.java")).isRegularFile();
        assertThat(output.resolve("sample/StockCases.java")).isRegularFile();
        assertThat(output.resolve("sample/stockCases.java")).doesNotExist();
    }

    @Test
    void preservesExistingOutputWhenGeneratedNamesCollideOnTheDestinationFilesystem() throws Exception {
        var first = Files.writeString(
                Files.createDirectory(directory.resolve("a")).resolve("Stock.bindings"),
                "package sample\nrecord StockState\ncount int\n");
        var second = Files.writeString(
                Files.createDirectory(directory.resolve("b")).resolve("stock.bindings"),
                "package sample\nrecord stockState\ncount int\n");
        var output = Files.createDirectory(directory.resolve("generated"));
        var previous = Files.writeString(output.resolve("previous.txt"), "previous successful output");
        var probe = Files.writeString(directory.resolve("case-probe"), "");
        var insensitive = Files.exists(directory.resolve("CASE-PROBE"));
        Files.delete(probe);
        var failure = catchThrowable(() -> StateBindings.generate(
                StateBindings.Format.TLC, directory, output, List.of(first, second), null, null));
        if (insensitive) {
            assertThat(failure).isInstanceOf(IOException.class);
            assertThat(previous).content().isEqualTo("previous successful output");
            assertThat(output.resolve("sample")).doesNotExist();
        } else {
            assertThat(failure).isNull();
            assertThat(previous).doesNotExist();
            assertThat(output.resolve("sample/StockState.java")).isRegularFile();
            assertThat(output.resolve("sample/stockState.java")).isRegularFile();
        }
        try (var files = Files.list(directory)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .noneMatch(name -> name.startsWith(".formal-bindings-"));
        }
    }

    @Test
    void preservesLegacyRecordNamesWhenSidecarCasingDiffersFromTheSelectedModel() throws Exception {
        Files.writeString(directory.resolve("Stock.als"), "pred Export {}\nrun Export for 1 expect 1\n");
        Files.writeString(directory.resolve("Stock.export"), "constant count value\n");
        Files.writeString(directory.resolve("stock.bindings"), "package sample\ncount string\n");
        var selected = directory.resolve("Stock.bindings");
        assumeTrue(Files.isRegularFile(selected));
        var output = directory.resolve("generated");
        StateBindings.generate(StateBindings.Format.ALLOY, directory, output, List.of(selected), null, null);
        assertThat(output.resolve("sample/StockState.java")).content().contains("record StockState(");
    }

    @Test
    void readsASuppliedDumpWithInlineBindingsWithoutAPrimaryConfiguration() throws Exception {
        assertThat(System.getProperty("formal.tlaplus.exportDirectory")).isNull();
        Files.writeString(directory.resolve("Stock.tla"), /* language=TLA+ */ """
                \\* @formal.binding package sample
                \\* @formal.binding count int
                \\* @formal.binding ready boolean
                \\* @formal.binding label string
                """);
        var output = directory.resolve("generated");
        StateBindings.generate(
                StateBindings.Format.TLC,
                directory,
                output,
                List.of(directory.resolve("Stock.bindings")),
                null,
                null,
                ignored -> {},
                List.of());
        var source = output.resolve("sample/StockState.java");
        assertCompiles(source);
        assertThat(output.resolve("sample/StockCases.java")).doesNotExist();
        var dump = Files.writeString(directory.resolve("supplied.dump"), """
                State 1:
                /\\ count = 7
                /\\ ready = TRUE
                /\\ label = "first"

                State 2:
                /\\ count = -2
                /\\ ready = FALSE
                /\\ label = "second"
                """);
        try (var loader = new URLClassLoader(
                new URL[] {output.toUri().toURL()}, getClass().getClassLoader())) {
            var record = loader.loadClass("sample.StockState");
            try (var states = (Stream<?>) record.getMethod("stream", Path.class).invoke(null, dump)) {
                var decoded = states.toList();
                assertThat(decoded).hasSize(2);
                assertThat(record.getMethod("count").invoke(decoded.get(0))).isEqualTo(7);
                assertThat(record.getMethod("ready").invoke(decoded.get(0))).isEqualTo(true);
                assertThat(record.getMethod("label").invoke(decoded.get(0))).isEqualTo("first");
                assertThat(record.getMethod("count").invoke(decoded.get(1))).isEqualTo(-2);
                assertThat(record.getMethod("ready").invoke(decoded.get(1))).isEqualTo(false);
                assertThat(record.getMethod("label").invoke(decoded.get(1))).isEqualTo("second");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false,false", "true,true,false", "false,false,false", "true,false,true"})
    void warnsBeforeMigratingTlcReadersWithoutAPrimaryConfiguration(boolean legacy, boolean primary, boolean outside)
            throws Exception {
        var source = Files.createDirectories(directory.resolve("models"));
        var model = (outside ? directory : source).resolve("Stock.tla");
        var schema = model.resolveSibling("Stock.bindings");
        var declarations = "package sample\ncount int\n";
        if (legacy) Files.writeString(schema, declarations);
        else
            Files.writeString(
                    model,
                    declarations
                            .lines()
                            .map(line -> "\\* @formal.binding " + line)
                            .collect(Collectors.joining("\n")));
        var warnings = new ArrayList<String>();
        StateBindings.generate(
                StateBindings.Format.TLC,
                source,
                directory.resolve("generated"),
                List.of(schema),
                null,
                null,
                warnings::add,
                primary ? List.of(schema) : List.of());
        if (legacy && !primary && !outside) {
            assertThat(warnings.get(0)).contains("stream()", "StockCases", "stream(Path)", "primary configuration");
            assertThat(warnings.get(1)).contains("is deprecated", "@formal.binding");
        } else assertThat(warnings).noneSatisfy(message -> assertThat(message).contains("stream(Path)"));
    }

    @ParameterizedTest
    @CsvSource({"record,true,recordState", "record,false,Snapshot", "1Counter,false,Snapshot"})
    void validatesGeneratedTypesInsteadOfTlcModuleNames(String module, boolean primary, String record)
            throws Exception {
        var model = directory.resolve(module + ".tla");
        Files.writeString(
                model,
                "\\* @formal.binding package sample\n\\* @formal.binding record " + record
                        + "\n\\* @formal.binding count int\n");
        var schema = directory.resolve(module + ".bindings");
        var output = directory.resolve("generated");
        StateBindings.generate(
                StateBindings.Format.TLC,
                directory,
                output,
                List.of(schema),
                null,
                null,
                ignored -> {},
                primary ? List.of(schema) : List.of());
        var generated = output.resolve("sample/" + record + ".java");
        assertThat(generated).content().contains("record " + record + "(int count)");
        var cases = output.resolve("sample/" + module + "Cases.java");
        if (primary) assertCompiles(generated, cases);
        else {
            assertThat(cases).doesNotExist();
            assertCompiles(generated);
        }
    }

    @Test
    void rejectsAnInvalidTlcCompanionNameWhenGeneratingIt() throws IOException {
        Files.writeString(
                directory.resolve("1Counter.tla"),
                "\\* @formal.binding package sample\n\\* @formal.binding record Snapshot\n\\* @formal.binding count int\n");
        assertThat(catchThrowable(() -> StateBindings.generate(
                        StateBindings.Format.TLC,
                        directory,
                        directory.resolve("generated"),
                        List.of(directory.resolve("1Counter.bindings")),
                        null,
                        null)))
                .hasMessageContaining("Invalid Java identifier 1CounterCases");
    }

    @ParameterizedTest
    @CsvSource({
        "TLC,Stock",
        "ALLIUM,Stock",
        "ALLOY,Stock",
        "LEAN,Stock",
        "ALLIUM,stock-v2",
        "ALLOY,stock-v2",
        "LEAN,stock-v2"
    })
    void generatesBindingsFromInlineDeclarations(StateBindings.Format format, String stem) throws Exception {
        var prefix = format == StateBindings.Format.TLC ? "\\*" : format == StateBindings.Format.ALLOY ? "//" : "--";
        var model = directory.resolve(stem + format.extension);
        Files.writeString(
                model,
                prefix + " @formal.binding package sample\n"
                        + prefix + " @formal.binding record Snapshot\n"
                        + prefix + " @formal.binding count int\n"
                        + (format == StateBindings.Format.ALLIUM || format == StateBindings.Format.ALLOY
                                ? prefix + " @formal.export output count count\n"
                                : ""));
        var reports = Files.createDirectories(directory.resolve("reports/" + stem + ".lean"));
        Files.writeString(reports.resolve("verification.log"), "count\n1\n");
        StateBindings.generate(
                format,
                directory,
                directory.resolve("generated"),
                List.of(directory.resolve(stem + ".bindings")),
                null,
                directory.resolve("reports"));
        assertThat(directory.resolve("generated/sample/Snapshot.java"))
                .content()
                .contains("record Snapshot(int count)");
    }

    @ParameterizedTest
    @CsvSource({
        "ALLIUM,record Snapshot",
        "ALLIUM,count",
        "ALLIUM,count int",
        "ALLOY,record Snapshot",
        "ALLOY,count",
        "ALLOY,count int"
    })
    void reportsAMissingExportPlanBeforeInferringBindings(StateBindings.Format format, String binding)
            throws Exception {
        var prefix = format == StateBindings.Format.ALLIUM ? "--" : "//";
        var model = Files.writeString(
                directory.resolve("Stock" + format.extension), prefix + " @formal.binding " + binding + "\n");
        assertThat(catchThrowable(() -> StateBindings.generate(
                        format,
                        directory,
                        directory.resolve("generated"),
                        List.of(directory.resolve("Stock.bindings")),
                        "sample",
                        null)))
                .hasMessageContaining(model + ": Missing @formal.export directives");
    }

    @Test
    void keepsLeanModelCasingWhenLegacySchemaCasingDiffers() throws IOException {
        Files.writeString(directory.resolve("Stock.lean"), "");
        assumeTrue(Files.exists(directory.resolve("stock.lean")));
        Files.writeString(directory.resolve("stock.bindings"), "count int\n");
        var report = Files.createDirectories(directory.resolve("reports/Stock.lean"));
        Files.writeString(report.resolve("verification.log"), "count\n1\n");
        var output = directory.resolve("generated");
        StateBindings.generate(
                StateBindings.Format.LEAN,
                directory,
                output,
                List.of(directory.resolve("Stock.bindings")),
                "sample",
                directory.resolve("reports"));
        assertThat(Files.readString(output.resolve("sample/StockState.java"))).contains("record StockState(int count)");
    }

    @Test
    void reportsTheOriginalLineOfAnInvalidBindingType() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.tla"), /* language=TLA+ */ """
            \\* @formal.binding package sample
            \\* ordinary comment
            \\* @formal.binding count invalid
            """);
        assertThat(catchThrowable(() -> StateBindings.generate(
                        StateBindings.Format.TLC,
                        directory,
                        directory.resolve("generated"),
                        List.of(directory.resolve("Stock.bindings")),
                        null,
                        null)))
                .hasMessageContaining(model + ":3: Unknown field type invalid");
    }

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
    void reportsTheConflictingEnumDeclarationLocation() {
        assertThat(catchThrowable(() -> generate("record StockState\ncount enum Flag ON=on\nFlag int\nunrelated int")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Stock.bindings:4: Field Flag conflicts with a binding enum")
                .hasMessageContaining("declared at " + directory.resolve("Stock.bindings") + ":3");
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
    void rejectsFieldsThatShadowTheQualifiedSupportReader(StateBindings.Format format) throws IOException {
        if (format == StateBindings.Format.ALLIUM || format == StateBindings.Format.ALLOY) {
            Files.writeString(directory.resolve("Stock.export"), "output io io\n");
        }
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
    void reportsTheModelForInlineGeneratedTypeConflicts() throws IOException {
        var model = Files.writeString(directory.resolve("Stock.tla"), /* language=TLA+ */ """
            \\* @formal.binding package io.github.rahulsom.formal.support
            \\* @formal.binding record TlcStates
            \\* @formal.binding count int
            """);
        assertThat(catchThrowable(() -> StateBindings.generate(
                        StateBindings.Format.TLC,
                        directory,
                        directory.resolve("generated"),
                        List.of(directory.resolve("Stock.bindings")),
                        null,
                        null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(model + ": Generated type")
                .hasMessageContaining("conflicts with a verifier support class");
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
        Files.writeString(report.resolve("verification.log"), """
            first\tsecond
            ready\t["ready"]
            """);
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
        var inferred = BindingInference.infer(StateBindings.Format.TLC, model);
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
        assertThat(BindingInference.infer(StateBindings.Format.TLC, model))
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
        var inferred = BindingInference.infer(StateBindings.Format.TLC, model);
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
        Files.writeString(directory.resolve("Stock.export"), """
            input item Item
            fixture count count item
            fixture label label item
            output total count
            replace count 1 one
            """);
        var inferred = BindingInference.infer(StateBindings.Format.ALLOY, model);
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
