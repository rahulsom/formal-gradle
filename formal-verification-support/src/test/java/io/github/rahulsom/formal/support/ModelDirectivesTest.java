package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonFactory;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ModelDirectivesTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({
        "Stock.allium,Stock.export,export",
        "Stock.allium,Stock.mutations,mutation",
        "Stock.als,Stock.export,export",
        "Stock.als.v2.als,Stock.export.v2.export,export",
        "Stock.tla,Stock.bindings,binding"
    })
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void rejectsDanglingSidecarSymlinks(String filename, String sidecar, String kind) throws Exception {
        var model = Files.writeString(directory.resolve(filename), "");
        var legacy = Files.createSymbolicLink(directory.resolve(sidecar), Path.of("missing-target"));
        assertThat(ModelDirectives.discover(model, kind).requiresValidation()).isTrue();
        assertThatThrownBy(() -> ModelDirectives.read(model, kind))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll(legacy.toString(), "regular file");
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void followsSidecarSymlinksToRegularFiles() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "");
        Files.writeString(directory.resolve("plan"), "constant label value\n");
        Files.createSymbolicLink(directory.resolve("Stock.export"), Path.of("plan"));
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("constant label value");
    }

    @Test
    void readsFirstLineTlaDirectivesAfterAUtf8Bom() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"), "\ufeff\\* @formal.binding count int\n---- MODULE Stock ----\n====\n");
        var declarations = ModelDirectives.read(model, "binding");
        assertThat(declarations.lines()).containsExactly("count int");
        assertThat(declarations.location(0)).isEqualTo(model + ":1");
        assertThat(ModelDirectives.discover(model, "binding").present()).isTrue();
    }

    @Test
    void rejectsAnExistingMutationDirectory() throws Exception {
        var model = directory.resolve("Stock.allium");
        var legacy = Files.createDirectory(directory.resolve("Stock.mutations"));
        assertThatThrownBy(() -> ModelDirectives.read(model, "mutation"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll(legacy.toString(), "regular file");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Stock.als.v2.export", "Stock.export.v2.export"})
    void rejectsAnExistingAlloyExportDirectory(String filename) throws Exception {
        var model = directory.resolve("Stock.als.v2.als");
        var legacy = Files.createDirectory(directory.resolve(filename));
        assertThat(ModelDirectives.discover(model, "export").requiresValidation())
                .isTrue();
        assertThatThrownBy(() -> ModelDirectives.read(model, "export"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll(legacy.toString(), "regular file");
    }

    @Test
    void doesNotUseAnAlloyFallbackOwnedByAnotherModel() throws Exception {
        var model =
                Files.writeString(directory.resolve("Stock.als.v2.als"), "// @formal.export constant value inline\n");
        Files.writeString(directory.resolve("Stock.export.v2.export"), "constant value other\n");
        Files.writeString(directory.resolve("Stock.export.v2.als"), "pred Export {}\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("constant value inline");
    }

    @Test
    void retainsAnOwnedAlloyFallbackWhenNoOtherPlanIsDeclared() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.als.v2.als"), "pred Export {}\n");
        var fallback = Files.writeString(directory.resolve("Stock.export.v2.export"), "constant value old\n");
        var owner = Files.writeString(directory.resolve("Stock.export.v2.als"), "pred Export {}\n");
        assertThat(ModelDirectives.discover(model, "export").present()).isTrue();
        var plan = ModelDirectives.read(model, "export");
        assertThat(plan.source()).isEqualTo(fallback);
        assertThat(plan.lines()).containsExactly("constant value old");
        var warnings = new ArrayList<String>();
        plan.warnIfLegacy(warnings::add);
        assertThat(warnings)
                .singleElement()
                .asString()
                .contains("copy its declarations", owner.toString(), "leave", fallback.toString(), "in place");
        var canonical = Files.writeString(directory.resolve("Stock.als.v2.export"), "constant value canonical\n");
        assertThat(ModelDirectives.read(model, "export").source()).isEqualTo(canonical);
        warnings.clear();
        ModelDirectives.read(model, "export").warnIfLegacy(warnings::add);
        assertThat(warnings)
                .singleElement()
                .asString()
                .contains("Stock.als.v2.states.tsv", "Stock.states.tsv.v2.states.tsv", "update readers");
    }

    @Test
    void warnsAnAlloyPlanOwnerToRetainSharedHistoricalFallbacks() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.export.v2.als"), "pred Export {}\n");
        var plan = Files.writeString(directory.resolve("Stock.export.v2.export"), "constant value old\n");
        Files.writeString(directory.resolve("Stock.als.v2.als"), "pred Export {}\n");
        var warnings = new ArrayList<String>();
        ModelDirectives.read(model, "export").warnIfLegacy(warnings::add);
        assertThat(warnings)
                .singleElement()
                .asString()
                .contains("every fallback consumer", "canonical plan", "inline", plan.toString(), "same change");
    }

    @Test
    void explainsTheAlloyCommandRequirementWhenMigratingLegacyPlans() throws Exception {
        var model = directory.resolve("Stock.als");
        Files.writeString(directory.resolve("Stock.export"), "constant value old\n");
        var warnings = new ArrayList<String>();
        ModelDirectives.read(model, "export").warnIfLegacy(warnings::add);
        assertThat(warnings).singleElement().asString().contains("exactly one", "Export", "expect 1");
    }

    @ParameterizedTest
    @CsvSource({"tla,\\*", "allium,--", "als,//", "als,--", "lean,--", "TLA,\\*", "ALLIUM,--", "ALS,//", "LEAN,--"})
    void readsNativeCommentsAndPreservesSourceLocations(String extension, String comment) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock." + extension),
                "\n"
                        + comment + " @formal.binding package sample\n"
                        + comment + " @formal.export output count count\n"
                        + comment + " @formal.binding count int\n");
        var bindings = ModelDirectives.read(model, "binding");
        assertThat(bindings.present()).isTrue();
        var warnings = new ArrayList<String>();
        bindings.warnIfLegacy(warnings::add);
        assertThat(warnings).isEmpty();
        assertThat(bindings.lines()).containsExactly("package sample", "count int");
        assertThat(bindings.location(1)).isEqualTo(model + ":4");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("output count count");
        assertThat(ModelDirectives.read(model, "mutation").present()).isFalse();
        var together = ModelDirectives.readAll(model, Set.of("binding", "export", "mutation"));
        assertThat(together.get("binding").lines()).containsExactlyElementsOf(bindings.lines());
        assertThat(together.get("binding").location(1)).isEqualTo(model + ":4");
        assertThat(together.get("export").lines()).containsExactly("output count count");
        assertThat(together.get("mutation").present()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "tla,\\*,empty",
        "allium,--,empty",
        "als,//,empty",
        "tla,\\*,comment",
        "allium,--,comment",
        "als,//,comment"
    })
    void explainsHowToPreserveInferenceWhenRemovingEmptyBindings(String extension, String comment, String content)
            throws Exception {
        var model = directory.resolve("Stock." + extension);
        Files.writeString(directory.resolve("Stock.bindings"), content.equals("empty") ? "" : "# infer fields\n");
        var bindings = ModelDirectives.read(model, "binding");
        var warnings = new ArrayList<String>();
        bindings.warnIfLegacy(warnings::add);
        assertThat(warnings)
                .singleElement()
                .asString()
                .contains(comment + " @formal.binding record <current generated name>", "inference", "remove");
    }

    @ParameterizedTest
    @CsvSource({"TLA,\\*", "ALLIUM,--", "ALS,//", "LEAN,--"})
    void resolvesLegacyBindingsWithUppercaseModelExtensions(String extension, String comment) throws Exception {
        var model = directory.resolve("Stock." + extension);
        var legacy = Files.writeString(directory.resolve("Stock.bindings"), "count int\n");
        var bindings = ModelDirectives.read(model, "binding");
        assertThat(bindings.source()).isEqualTo(legacy);
        assertThat(bindings.lines()).containsExactly("count int");
        var warnings = new ArrayList<String>();
        bindings.warnIfLegacy(warnings::add);
        assertThat(warnings).singleElement().asString().contains(comment + " @formal.binding");
    }

    @ParameterizedTest
    @CsvSource({"tla,\\*,(*,*)", "als,//,/*,*/"})
    void ignoresStringsAndNestedBlockComments(String extension, String comment, String open, String close)
            throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock." + extension),
                open + "\n"
                        + (extension.equals("als") ? "inner\n" : open + " inner " + close + "\n")
                        + comment + " @formal.binding ignored int\n" + close + "\n"
                        + "\"a multiline string\n" + comment + " @formal.binding ignored int\n\"\n"
                        + "value \"" + comment + " @formal.binding ignored int\"\n"
                        + comment + " @formal.binding count int\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @CsvSource({"binding,bindings,count int", "export,export,output count count", "mutation,mutations,require_veto Veto"
    })
    void warnsWithAMigrationExampleWhenALegacyFileIsUsed(String kind, String extension, String declaration)
            throws Exception {
        var model = directory.resolve("Stock.allium");
        var legacy = Files.writeString(directory.resolve("Stock." + extension), "# note\n" + declaration + "\n");
        var directives = ModelDirectives.read(model, kind);
        var warnings = new ArrayList<String>();
        directives.warnIfLegacy(warnings::add);
        assertThat(directives.lines()).containsExactly(declaration);
        assertThat(warnings)
                .singleElement()
                .asString()
                .contains(legacy.toString(), "-- @formal." + kind, model.toString());
    }

    @ParameterizedTest
    @CsvSource({"false,space", "true,space", "true,tab"})
    void preservesMeaningfulExportWhitespace(boolean inline, String delimiter) throws Exception {
        var model = directory.resolve("Stock.als");
        var separator = delimiter.equals("tab") ? "\t" : " ";
        var exports = "constant" + separator + "label word  \nreplace" + separator + "label word \n";
        if (inline) {
            Files.writeString(
                    model,
                    exports.lines()
                            .map(line -> "// @formal.export " + line + "\n")
                            .collect(Collectors.joining()));
        } else {
            Files.writeString(directory.resolve("Stock.export"), exports);
        }
        assertThat(ModelDirectives.read(model, "export").lines())
                .containsExactlyElementsOf(exports.lines().toList());
    }

    @ParameterizedTest
    @CsvSource({"allium,--", "als,//"})
    void acceptsWhitespaceSafeEmptyInlineReplacements(String extension, String comment) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock." + extension), comment + " @formal.export replace label old \"\"\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("replace label old ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\\\"\\\"", "json:value", " leading and trailing ", "\\", "$"})
    void decodesExplicitJsonReplacementDestinations(String replacement) throws Exception {
        var encoded = new StringWriter();
        try (var generator = new JsonFactory().createGenerator(encoded)) {
            generator.writeString(replacement);
        }
        var model = Files.writeString(
                directory.resolve("Stock.allium"), "-- @formal.export replace label old json:" + encoded + "\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("replace label old " + replacement);
    }

    @Test
    void locatesMalformedJsonReplacementDestinations() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.als"), "\n// @formal.export replace label old json:not-a-string\n");
        assertThatThrownBy(() -> ModelDirectives.read(model, "export"))
                .hasMessageContainingAll(model + ":2", "JSON replacement");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\t", "\\n", "\\r", "\\r\\n"})
    void rejectsJsonReplacementDestinationsWithTsvDelimiters(String escape) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"), "\n-- @formal.export replace label old json:\"" + escape + "\"\n");
        assertThatThrownBy(() -> ModelDirectives.read(model, "export"))
                .hasMessageContainingAll(model + ":2", "TSV", "tabs", "line breaks");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\t", "\r"})
    void rejectsLiteralReplacementDestinationsWithTsvDelimiters(String delimiter) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"),
                "\n-- @formal.export replace label old before" + delimiter + "after\n");
        assertThatThrownBy(() -> ModelDirectives.read(model, "export"))
                .hasMessageContainingAll(model + ":2", "TSV", "tabs", "line breaks");
    }

    @Test
    void preservesLongMappingGapsAndMeaningfulUnicodeWhitespace() throws Exception {
        var payload = "map label" + " ".repeat(100_000) + "old=value\u2003";
        var model = Files.writeString(directory.resolve("Stock.als"), "// @formal.export " + payload + "   \n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly(payload);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0085", "\u2028", "\u2029"})
    void preservesQuoteMarkersBeforeUnicodeSeparators(String separator) throws Exception {
        var payload = "replace label old \"\"" + separator;
        var model = Files.writeString(directory.resolve("Stock.allium"), "-- @formal.export " + payload + "\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly(payload);
    }

    @ParameterizedTest
    @CsvSource({"allium,--", "als,//"})
    void preservesQuoteMarkersWithinLiteralReplacementDestinations(String extension, String comment) throws Exception {
        var payload = "replace label  - \"\"";
        var model = Files.writeString(
                directory.resolve("Stock." + extension), comment + " @formal.export " + payload + "\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly(payload);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "import Lean\n-- @formal.binding ignored int",
                /* language=lean4 */ """
                    def text := render!"{"/-"}"
                    -- @formal.binding ignored int\
                    """,
                /* language=lean4 */ """
                    def text := r#"
                    -- @formal.binding ignored int
                    "#\
                    """,
                /* language=lean4 */ """
                    def text := "
                    -- @formal.bindng ignored int
                    "\
                    """
            })
    void readsOnlyTheLeanDirectivePreamble(String code) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.lean"),
                "-- license\n/- outer /- nested -/\n-- @formal.binding ignored int\n-/\n"
                        + "\n-- @formal.binding count int\n" + code + "\n");
        var directives = ModelDirectives.read(model, "binding");
        assertThat(directives.lines()).containsExactly("count int");
        assertThat(directives.location(0)).isEqualTo(model + ":6");
        assertThat(ModelDirectives.discover(model, "binding").requiresValidation())
                .isFalse();
    }

    @Test
    void doesNotEnableBindingsFromLeanCommentsAfterCode() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.lean"), /* language=lean4 */ """
                    def text := render!"{"/-"}"
                    -- @formal.binding ignored int
                    """);
        assertThat(ModelDirectives.discover(model, "binding").present()).isFalse();
        assertThat(ModelDirectives.read(model, "binding").present()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"---- MODULE Stock ----", "---- MODULE\nStock ----", "prose \" ---- MODULE Stock ----"})
    void resumesAtTheTlaModuleAfterUnstructuredPreambleText(String header) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"), "\" preamble\n" + header + "\n\\* @formal.binding count int\n====\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\" preamble", "(* unmatched prose", "plain text"})
    void readsTlaDirectivesAfterArbitraryPreambleProse(String preamble) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                preamble + "\n\\* @formal.binding count int\n---- MODULE Stock ----\n====\n");
        var declarations = ModelDirectives.read(model, "binding");
        assertThat(declarations.lines()).containsExactly("count int");
        assertThat(declarations.location(0)).isEqualTo(model + ":2");
        assertThat(ModelDirectives.discover(model, "binding").present()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"(*\n\\* @formal.binding ignored int\n*)", "(* outer\n(* nested *)\n*)"})
    void ignoresBalancedCommentsInTlaPreambles(String preamble) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                preamble + "\n\\* @formal.binding count int\n---- MODULE Stock ----\n====\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\" epilogue", "(* epilogue", "plain text"})
    void readsTlaDirectivesAfterArbitraryEpilogueProse(String epilogue) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                "---- MODULE Stock ----\n====\n" + epilogue + "\n\\* @formal.binding count int\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "(*\n\\* @formal.binding ignored int\n*)",
                "(* outer\n(*\n\\* @formal.binding ignored int\n*)\n*)",
                "(* unmatched prose\n(*\n\\* @formal.binding ignored int\n*)"
            })
    void ignoresBalancedCommentsInTlaEpilogues(String epilogue) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                "---- MODULE Stock ----\n====\n" + epilogue + "\n\\* @formal.binding count int\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @Test
    void ignoresAnEpilogueCommentOpenedOnTheTlaTerminatorLine() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                "---- MODULE Stock ----\n==== (*\n\\* @formal.binding ignored int\n*)\n\\* @formal.binding count int\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @Test
    void keepsLexingTlaCodeAfterANestedModuleEnds() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                "---- MODULE Stock ----\n---- MODULE Inner ----\n====\n(*\n\\* @formal.binding ignored int\n*)\n\\* @formal.binding count int\n====\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @Test
    void readsDirectivesAfterLongTlaSeparators() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                "-".repeat(100_000) + "\n---- MODULE Stock ----\n\\* @formal.binding count int\n====\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(strings = {"(* unmatched prose", "----\nMODULE False \"", "\\* prose with (*", "---> 1 (*"})
    void findsTlaModulesAfterArbitraryPreambleText(String preamble) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.tla"),
                preamble + "\n---- MODULE Stock ----\n\\* @formal.binding count int\n====\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/-! Module documentation -/", "/-- Declaration documentation -/"})
    void stopsTheLeanPreambleAtDocumentationCommands(String documentation) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.lean"),
                "-- @formal.binding count int\n" + documentation + "\n-- @formal.binding ignored int\n");
        var declarations = ModelDirectives.read(model, "binding");
        assertThat(declarations.lines()).containsExactly("count int");
        assertThat(declarations.location(0)).isEqualTo(model + ":1");
    }

    @Test
    void skipsDocumentationTokensInsideOrdinaryLeanBlockComments() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.lean"),
                "/- /-! Nested docs -/\n/-- More docs -/ -/\n-- @formal.binding count int\nimport Lean\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\\\r\n"})
    void endsUnterminatedAlliumStringsAtUnescapedLineFeeds(String newline) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"), "value \"unclosed" + newline + "-- @formal.binding count int\n");
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
        Files.writeString(directory.resolve("Stock.bindings"), "count int\n");
        assertThatThrownBy(() -> ModelDirectives.read(model, "binding"))
                .hasMessageContaining("both inline and in the legacy file");
    }

    @Test
    void preservesAlliumStringsAcrossEscapedLineFeeds() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), /* language=allium */ """
                    value "continued\\
                    -- @formal.binding ignored int"
                    -- @formal.binding count int
                    """);
        assertThat(ModelDirectives.read(model, "binding").lines()).containsExactly("count int");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void endsUnterminatedAlliumBackticksAtLineBoundaries(String newline) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"),
                "a `\"" + newline
                        + "-- @formal.export output first first\n` literal\n-- @formal.export output count count\n");
        assertThat(ModelDirectives.read(model, "export").lines())
                .containsExactly("output first first", "output count count");
    }

    @Test
    void endsAlliumBackticksAtCarriageReturns() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"), "a `\r\"`\"\n-- @formal.export output count count\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("output count count");
    }

    @ParameterizedTest
    @ValueSource(strings = {"allium", "lean"})
    void keepsBareCarriageReturnsInsideNativeLineComments(String extension) throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock." + extension),
                "-- ordinary\r-- @formal.binding ignored int\n-- @formal.binding count int\n");
        var declarations = ModelDirectives.read(model, "binding");
        assertThat(declarations.lines()).containsExactly("count int");
        assertThat(declarations.location(0)).isEqualTo(model + ":2");
    }

    @Test
    void trimsAlliumColumnWhitespaceWithoutChangingReplacements() throws Exception {
        var model = Files.writeString(
                directory.resolve("Stock.allium"),
                "-- @formal.export output passed passed  \n-- @formal.export replace label old  \n");
        assertThat(ModelDirectives.read(model, "export").lines())
                .containsExactly("output passed passed", "replace label old  ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"initial phase ready  ", "witness Ready phase=ready  "})
    void preservesAlliumLiteralWhitespaceWhenMovingExportsInline(String instruction) throws Exception {
        var legacy = directory.resolve("Legacy.allium");
        Files.writeString(directory.resolve("Legacy.export"), instruction + "\n");
        var model = Files.writeString(directory.resolve("Inline.allium"), "-- @formal.export " + instruction + "\n");
        assertThat(ModelDirectives.read(model, "export").lines())
                .containsExactlyElementsOf(
                        ModelDirectives.read(legacy, "export").lines())
                .containsExactly(instruction);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Stock", "Stock.v2", "Stock.allium", "Stock.ALLIUM"})
    void supportsLegacyDeclarationsForAlliumModelNames(String filename) throws Exception {
        var model = directory.resolve(filename);
        var stem = filename.endsWith(".allium") ? filename.substring(0, filename.length() - 7) : filename;
        Files.writeString(directory.resolve(stem + ".export"), "output count count\n");
        Files.writeString(directory.resolve(stem + ".mutations"), "require_veto Veto\n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly("output count count");
        assertThat(ModelDirectives.read(model, "mutation").lines()).containsExactly("require_veto Veto");
    }

    @ParameterizedTest
    @ValueSource(strings = {"binding", "export", "mutation"})
    void identifiesTheKindModelAndSidecarInReadErrors(String kind) throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "-- model\n");
        var extension = kind.equals("binding") ? "bindings" : kind.equals("mutation") ? "mutations" : "export";
        var sidecar = Files.write(directory.resolve("Stock." + extension), new byte[] {(byte) 0xc3});
        assertThatThrownBy(() -> ModelDirectives.read(model, kind))
                .isInstanceOf(IOException.class)
                .hasMessageContainingAll("@formal." + kind, model.toString(), sidecar.toString())
                .hasCauseInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"input flag Flag", "output flag flag", "uppercase flag"})
    void trimsNonLiteralAlloyExportWhitespace(String instruction) throws Exception {
        var model = Files.writeString(directory.resolve("Stock.als"), "// @formal.export " + instruction + "  \n");
        assertThat(ModelDirectives.read(model, "export").lines()).containsExactly(instruction);
    }

    @ParameterizedTest
    @ValueSource(strings = {"fallback", "ambiguous", "mixed"})
    void supportsTheOlderAlloySidecarNamingConvention(String representation) throws Exception {
        var model = directory.resolve("Stock.als.v2.als");
        var fallback = Files.writeString(directory.resolve("Stock.export.v2.export"), "constant value old\n");
        if (representation.equals("mixed")) {
            Files.writeString(model, "// @formal.export constant value inline\n");
            assertThatThrownBy(() -> ModelDirectives.read(model, "export")).hasMessageContaining("both inline and");
        } else if (representation.equals("ambiguous")) {
            var other = Files.writeString(directory.resolve("Stock.als.v2.export"), "constant value other\n");
            assertThat(ModelDirectives.discover(model, "export").present()).isTrue();
            assertThatThrownBy(() -> ModelDirectives.read(model, "export"))
                    .hasMessageContainingAll(
                            "both legacy export plans", fallback.toString(), other.toString(), "@formal.export");
        } else {
            var plan = ModelDirectives.read(model, "export");
            assertThat(plan.source()).isEqualTo(fallback);
            assertThat(plan.lines()).containsExactly("constant value old");
            var warnings = new ArrayList<String>();
            plan.warnIfLegacy(warnings::add);
            assertThat(warnings).singleElement().asString().contains("@formal.export");
            assertThat(warnings.get(0))
                    .contains("Stock.als.v2.states.tsv", "Stock.states.tsv.v2.states.tsv", "update readers");
        }
    }

    @Test
    void rejectsMixedDeclarationsOfTheSameKindButAllowsDifferentKinds() throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "-- @formal.binding count int\n");
        Files.writeString(directory.resolve("Stock.export"), "output count count\n");
        assertThat(ModelDirectives.read(model, "export").present()).isTrue();
        Files.writeString(directory.resolve("Stock.bindings"), "count int\n");
        assertThat(ModelDirectives.discover(model, "binding").present()).isTrue();
        assertThatThrownBy(() -> ModelDirectives.read(model, "binding"))
                .hasMessageContaining(model + ":1")
                .hasMessageContaining("both inline and");
    }

    @ParameterizedTest
    @CsvSource({
        "binding,export",
        "binding,mutation",
        "export,binding",
        "export,mutation",
        "mutation,binding",
        "mutation,export"
    })
    void ignoresMissingPayloadsForOtherRecognizedKinds(String declared, String consumed) throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "-- @formal." + declared + "\n");
        assertThat(ModelDirectives.read(model, consumed).present()).isFalse();
        assertThat(ModelDirectives.discover(model, consumed).requiresValidation())
                .isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "@formal.binding,binding",
        "@formal.bindng count int,binding",
        "@formal.export,export",
        "@formal.mutation,mutation"
    })
    void rejectsMalformedDirectivesAtTheSourceLine(String directive, String kind) throws Exception {
        var model = Files.writeString(directory.resolve("Stock.allium"), "\n-- " + directive + "\n");
        assertThatThrownBy(() -> ModelDirectives.read(model, kind)).hasMessageContaining(model + ":2");
    }
}
