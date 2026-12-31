package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.JsonFactory;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.repositories.IvyArtifactRepository;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class VerificationPluginDefaultsTest {
    @TempDir
    Path projectDirectory;

    private Project project;

    @BeforeEach
    void createProject() throws IOException {
        projectDirectory = projectDirectory.toRealPath();
        project = ProjectBuilder.builder()
                .withProjectDir(projectDirectory.toFile())
                .build();
    }

    @Test
    void tracksTheJsonParserInTheForkedRunnerClasspath() throws Exception {
        project.getPluginManager().apply("io.github.rahulsom.formal.alloy");
        var task = (VerificationTask) project.getTasks().getByName("alloyCheck");
        var parser = new File(JsonFactory.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        assertThat(task.getRunnerClasspath().getFiles()).contains(parser);
    }

    @Test
    void deduplicatesLegacyTlcSchemaAliasesWhenTheModelIsMissing() throws Exception {
        var schema = write("src/main/tlaplus/Stock.bindings");
        assumeTrue(Files.exists(schema.resolveSibling("stock.bindings")));
        Files.writeString(schema, "package sample\nrecord Snapshot\ncount int\n");
        write("src/main/tlaplus/stock.cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var task = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(task.getSchemaPaths().get()).containsExactly("Stock.bindings");
        task.generate();
        assertThat(task.getOutputDirectory().get().file("sample/Snapshot.java").getAsFile())
                .content()
                .contains("record Snapshot(int count)");
    }

    @Test
    void discoversInlineBindingsFromASelectedTlcScenarioWithoutEnablingPrimaryExports() throws IOException {
        var model = write("src/main/tlaplus/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        write("src/main/tlaplus/Stock/Regression.cfg");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getIncludes().set(List.of("Stock/Regression.cfg"));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).containsExactly("Stock.bindings");
        assertThat(bindings.getBindingFiles().getFiles()).containsExactly(model.toFile());
        assertThat(extension.getExportStates().get()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TLA", "TlA"})
    void discoversStandaloneTlcModulesWithCaseAliasedExtensions(String suffix) throws IOException {
        var model = write("src/main/tlaplus/Stock." + suffix);
        assumeTrue(Files.exists(model.resolveSibling("Stock.tla")));
        Files.writeString(model, "\\* @formal.binding package sample\n\\* @formal.binding count int\n");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).containsExactly("Stock.bindings");
        assertThat(bindings.getBindingFiles().getFiles()).containsExactly(model.toFile());
        bindings.generate();
        assertThat(bindings.getOutputDirectory()
                        .get()
                        .file("sample/StockState.java")
                        .getAsFile())
                .content()
                .contains("record StockState(int count)");
    }

    @Test
    void ignoresInlineBindingsWhenEveryTlcScenarioForTheModelIsExcluded() throws IOException {
        var model = write("src/main/tlaplus/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        write("src/main/tlaplus/Stock/Regression.cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getExcludes().set(List.of("Stock/**"));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).isEmpty();
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void ignoresDanglingCaseAliasesForExcludedTlcConfigurations() throws IOException {
        var model = write("src/main/tlaplus/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        write("src/main/tlaplus/Stock.cfg");
        var dangling = model.resolveSibling("Excluded.tla");
        Files.createSymbolicLink(dangling, Path.of("missing.tla"));
        assumeTrue(Files.exists(model.resolveSibling("excluded.tla"), LinkOption.NOFOLLOW_LINKS));
        write("src/main/tlaplus/excluded.cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getExcludes().set(List.of("excluded.cfg"));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).containsExactly("Stock.bindings");
    }

    @ParameterizedTest
    @CsvSource({"allium,allium,Allium", "alloy,als,Alloy"})
    void deduplicatesLegacySchemasWhoseCasingDiffersFromTheSelectedModel(
            String language, String extension, String suffix) throws IOException {
        var model = write("src/main/" + language + "/Stock." + extension);
        assumeTrue(Files.exists(model.resolveSibling("stock." + extension)));
        Files.writeString(
                write("src/main/" + language + "/stock.bindings"), "package sample\nrecord Snapshot\ncount int\n");
        Files.writeString(write("src/main/" + language + "/Stock.export"), "output count count\n");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var bindings = (StateBindingsTask) project.getTasks().getByName("generate" + suffix + "Bindings");
        assertThat(bindings.getSchemaPaths().get()).containsExactly("Stock.bindings");
        bindings.generate();
        assertThat(bindings.getOutputDirectory()
                        .get()
                        .file("sample/Snapshot.java")
                        .getAsFile())
                .content()
                .contains("\"Stock." + extension + "\"");
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void generatesTheSameGroupedTlcModelThatWasFingerprintedThroughASymlink() throws IOException {
        var model = write("models/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        var other = write("external/Stock.tla");
        Files.writeString(other, "\\* @formal.binding count string\n");
        var configuration = write("external/scenarios/Regression.cfg");
        Files.createSymbolicLink(projectDirectory.resolve("models/Stock"), configuration.getParent());
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension
                .getSourceDirectory()
                .set(project.getLayout().getProjectDirectory().dir("models/Stock"));
        extension.getBindingPackage().set("sample");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getBindingFiles().getFiles())
                .contains(model.toFile())
                .doesNotContain(other.toFile());
        bindings.generate();
        assertThat(bindings.getOutputDirectory()
                        .get()
                        .file("sample/StockState.java")
                        .getAsFile())
                .content()
                .contains("record StockState(int count)");
    }

    @ParameterizedTest
    @CsvSource({
        "Stock,true,false",
        "Stock,false,false",
        "Stock,false,true",
        "Models/Stock,true,false",
        "Models/Stock,false,false",
        "Models/Stock,false,true",
        "models/Stock,true,false",
        "models/Stock,false,false",
        "models/Stock,false,true"
    })
    void tracksCaseOnlyModelAliasesOnCaseInsensitiveFilesystems(String name, boolean explicitIncludes, boolean grouped)
            throws IOException {
        var model = write("src/main/tlaplus/" + name + ".tla");
        Files.writeString(model, "\\* @formal.binding record Snapshot\n\\* @formal.binding count int\n");
        var alias = name.replace("Stock", "stock");
        assumeTrue(Files.exists(projectDirectory.resolve("src/main/tlaplus/" + alias + ".tla")));
        write("src/main/tlaplus/" + alias + ".cfg");
        if (grouped) write("src/main/tlaplus/" + name + "/Regression.cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        if (explicitIncludes) extension.getIncludes().set(List.of(alias + ".cfg"));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).containsExactly(alias + ".bindings");
        assertThat(bindings.getBindingFiles().getFiles()).containsExactly(model.toFile());
        bindings.generate();
    }

    @ParameterizedTest
    @CsvSource({"ς,Σ", "σ,Σ", "ſ,S", "ı,I"})
    void tracksUnicodeCaseAliases(String modelName, String alias) throws IOException {
        var model = write("src/main/tlaplus/" + modelName + ".tla");
        assumeTrue(Files.exists(model.resolveSibling(alias + ".tla")));
        Files.writeString(model, "\\* @formal.binding record Snapshot\n\\* @formal.binding count int\n");
        write("src/main/tlaplus/" + alias + ".cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getBindingFiles().getFiles()).containsExactly(model.toFile());
        bindings.generate();
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void retainsAutomaticExportsForAnUnreadableSingleModel() throws IOException {
        var model = write("src/main/alloy/Stock.als");
        Files.writeString(model, "// @formal.binding count int\n// @formal.export constant count 1\n");
        var permissions = Files.getPosixFilePermissions(model);
        try {
            Files.setPosixFilePermissions(model, Set.of());
            assumeTrue(!Files.isReadable(model));
            project.getPluginManager().apply("java");
            project.getPluginManager().apply("io.github.rahulsom.formal.alloy");
            var extension = (VerificationExtension) project.getExtensions().getByName("alloy");
            var verifier = (VerificationTask) project.getTasks().getByName("alloyCheck");
            assertThat(verifier.getExportStates().get()).isTrue();
            var bindings = (StateBindingsTask) project.getTasks().getByName("generateAlloyBindings");
            assertThat(catchThrowable(bindings::generate))
                    .isInstanceOf(IOException.class)
                    .hasMessageContainingAll("Cannot read", model.toString());
            extension.getExportStates().set(false);
            assertThat(verifier.getExportStates().get()).isFalse();
        } finally {
            Files.setPosixFilePermissions(model, permissions);
        }
    }

    @ParameterizedTest
    @CsvSource({"alloy,als,//,constant count 1", "allium,allium,--,output count count"})
    void validatesBareBindingsWithoutEnablingAutomaticExports(
            String language, String suffix, String comment, String export) throws IOException {
        var model = write("src/main/" + language + "/Stock." + suffix);
        Files.writeString(model, comment + " @formal.binding\n" + comment + " @formal.export " + export + "\n");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var verify = (VerificationTask) project.getTasks().getByName(language + "Check");
        assertThat(verify.getExportStates().get()).isFalse();
        var bindings = (StateBindingsTask)
                project.getTasks().getByName("generate" + (language.equals("alloy") ? "Alloy" : "Allium") + "Bindings");
        assertThat(bindings.getSchemaPaths().get()).isEmpty();
        assertThat(bindings.getValidationPaths().get()).containsExactly("Stock." + suffix);
        assertThat(catchThrowable(bindings::generate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll(model + ":1", "Expected @formal.binding");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void discoversGroupedModelsWithUnlistableParents(boolean excluded) throws IOException {
        var outside = write("models/Stock.tla");
        Files.writeString(outside, "\\* @formal.binding count int\n");
        write("models/Stock/Regression.cfg");
        var selected = write("models/Stock/Other.tla");
        Files.writeString(selected, "\\* @formal.binding count int\n");
        write("models/Stock/Other.cfg");
        var parent = outside.getParent();
        var permissions = Files.getPosixFilePermissions(parent);
        try {
            Files.setPosixFilePermissions(
                    parent, Set.of(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.OWNER_WRITE));
            assumeTrue(!Files.isReadable(parent));
            project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
            var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
            extension
                    .getSourceDirectory()
                    .set(project.getLayout().getProjectDirectory().dir("models/Stock"));
            if (excluded) extension.getExcludes().set(List.of("Regression.cfg"));
            var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
            if (excluded) {
                assertThat(bindings.getSchemaPaths().get()).containsExactly("Other.bindings");
                assertThat(bindings.getBindingFiles().getFiles()).containsExactly(selected.toFile());
            } else {
                assertThat(bindings.getSchemaPaths().get()).containsExactly("../Stock.bindings", "Other.bindings");
                assertThat(bindings.getBindingFiles().getFiles())
                        .containsExactlyInAnyOrder(selected.toFile(), outside.toFile());
            }
            bindings.generate();
        } finally {
            Files.setPosixFilePermissions(parent, permissions);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tracksUnicodeEquivalentModelAliases(boolean decomposedModel) throws IOException {
        var modelName = Normalizer.normalize("Café", decomposedModel ? Normalizer.Form.NFD : Normalizer.Form.NFC);
        var alias = Normalizer.normalize("Café", decomposedModel ? Normalizer.Form.NFC : Normalizer.Form.NFD);
        var model = write("src/main/tlaplus/" + modelName + ".tla");
        assumeTrue(Files.exists(model.resolveSibling(alias + ".tla")));
        Files.writeString(model, "\\* @formal.binding record Snapshot\n\\* @formal.binding count int\n");
        write("src/main/tlaplus/" + alias + ".cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        var tracked = bindings.getBindingFiles().getFiles();
        assertThat(tracked).hasSize(1);
        assertThat(Files.isSameFile(tracked.iterator().next().toPath(), model)).isTrue();
        bindings.generate();
    }

    @Test
    void keepsExactUnicodeDistinctHardLinkEntries() throws IOException {
        var composed = write("src/main/tlaplus/Café.tla");
        var decomposed = composed.resolveSibling(Normalizer.normalize("Café.tla", Normalizer.Form.NFD));
        assumeTrue(!Files.exists(decomposed));
        Files.createLink(decomposed, composed);
        var paths = new SourcePaths();
        assertThat(paths.canonical(composed)).isEqualTo(composed);
        assertThat(paths.canonical(decomposed)).isEqualTo(decomposed);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsGeneratedTypeNamesWhenConfigurationCasingDiffers(boolean legacy) throws IOException {
        var model = write("src/main/tlaplus/Stock.tla");
        assumeTrue(Files.exists(model.resolveSibling("stock.tla")));
        if (legacy) {
            Files.writeString(write("src/main/tlaplus/Stock.bindings"), "count int\n");
        } else {
            Files.writeString(model, "\\* @formal.binding count int\n");
        }
        write("src/main/tlaplus/stock.cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getBindingPackage().set("sample");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        bindings.generate();
        for (var type : List.of("StockState", "StockCases")) {
            assertThat(bindings.getOutputDirectory()
                            .get()
                            .file("sample/" + type + ".java")
                            .getAsFile())
                    .isFile()
                    .content()
                    .contains("\"stock.tla\"", type.equals("StockState") ? "record StockState(" : "class StockCases");
        }
    }

    @Test
    void doesNotTrackUnselectedModelsUnderCaseDistinctParents() throws IOException {
        var selected = write("src/main/tlaplus/Models/Stock.tla");
        assumeTrue(!Files.exists(selected.getParent().resolveSibling("models")));
        var other = write("src/main/tlaplus/models/Other.tla");
        var unselected = write("src/main/tlaplus/models/Stock.tla");
        assumeTrue(!Files.isSameFile(selected, unselected));
        var source = project.getLayout().getProjectDirectory().dir("src/main/tlaplus");
        assertThat(ConformanceSources.bindingFiles(
                                source, Set.of("Models/Stock.tla", "models/Other.tla"), project.getObjects())
                        .getFiles())
                .containsExactlyInAnyOrder(selected.toFile(), other.toFile());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void tracksInputsThroughLexicalSymlinkParents() throws IOException {
        var target = write("external/Stock.tla");
        var source = project.getLayout().getProjectDirectory().dir("src/main/tlaplus");
        Files.createDirectories(source.getAsFile().toPath());
        var link = Files.createSymbolicLink(source.getAsFile().toPath().resolve("models"), target.getParent());
        assertThat(ConformanceSources.bindingFiles(source, Set.of("models/Stock.tla"), project.getObjects())
                        .getFiles())
                .containsExactly(link.resolve("Stock.tla").toFile());
    }

    @Test
    void doesNotTrackUnselectedCaseDifferingHardLinks() throws IOException {
        var model = write("src/main/tlaplus/Stock.tla");
        var unselected = model.resolveSibling("stock.tla");
        assumeTrue(!Files.exists(unselected));
        Files.writeString(model, "\\* @formal.binding count int\n");
        Files.createLink(unselected, model);
        write("src/main/tlaplus/Stock.cfg");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getIncludes().set(List.of("Stock.cfg"));
        var task = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(task.getBindingFiles().getFiles()).containsExactly(model.toFile());
    }

    @Test
    void keepsBindingsForDistinctHardLinkedModelEntries() throws IOException {
        var east = write("src/main/tlaplus/east/Stock.tla");
        var west = projectDirectory.resolve("src/main/tlaplus/west/Stock.tla");
        Files.createDirectories(west.getParent());
        Files.createLink(west, east);
        for (var side : List.of("east", "west")) {
            write("src/main/tlaplus/" + side + "/Stock.cfg");
            var schema = write("src/main/tlaplus/" + side + "/Stock.bindings");
            Files.writeString(schema, "package " + side + "\ncount int\n");
        }
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).containsExactly("east/Stock.bindings", "west/Stock.bindings");
        bindings.generate();
        for (var side : List.of("east", "west")) {
            assertThat(bindings.getOutputDirectory()
                            .get()
                            .file(side + "/StockState.java")
                            .getAsFile())
                    .isFile();
        }
    }

    @Test
    void tracksOlderAlloySidecarNamesAsBindingInputs() throws IOException {
        var model = write("src/main/alloy/Stock.als.v2.als");
        Files.writeString(model, "// @formal.binding record Snapshot\n// @formal.binding count string\n");
        var fallback = write("src/main/alloy/Stock.export.v2.export");
        Files.writeString(fallback, "constant count value\n");
        project.getPluginManager().apply("io.github.rahulsom.formal.alloy");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateAlloyBindings");
        assertThat(bindings.getBindingFiles().getFiles()).contains(model.toFile(), fallback.toFile());
    }

    @Test
    void tracksTheModelThatOwnsAnAlloyFallbackName() throws IOException {
        var model = write("src/main/alloy/Stock.als.v2.als");
        Files.writeString(model, "// @formal.binding record Snapshot\n// @formal.binding value string\n");
        Files.writeString(write("src/main/alloy/Stock.export.v2.export"), "constant value old\n");
        var owner = write("src/main/alloy/Stock.export.v2.als");
        project.getPluginManager().apply("io.github.rahulsom.formal.alloy");
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateAlloyBindings");
        assertThat(bindings.getBindingFiles().getFiles()).contains(owner.toFile());
    }

    @Test
    void prunesUnrelatedDirectoriesFromExternalBindingInputs() throws IOException {
        var model = write("models/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        write("models/Stock/Regression.cfg");
        write("models/unrelated/deep/file.txt");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension
                .getSourceDirectory()
                .set(project.getLayout().getProjectDirectory().dir("models/Stock"));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        var visited = new ArrayList<String>();
        bindings.getBindingFiles()
                .getAsFileTree()
                .visit(file -> visited.add(file.getRelativePath().getPathString()));
        assertThat(visited).doesNotContain("unrelated", "unrelated/deep", "unrelated/deep/file.txt");
        assertThat(bindings.getBindingFiles().getFiles()).containsExactly(model.toFile());
    }

    @ParameterizedTest
    @CsvSource({
        "**/*.cfg,**/Other.cf?,true",
        "**/*.cf?,**/Other.cfg,true",
        "**/*.cf?,**/Stock.cf?,false",
        "/Stock.cfg,Other.cfg,true",
        "//Stock.cfg,Other.cfg,true",
        "**/*.cfg,/Stock.cfg,false",
        "/,Other.cfg,true",
        "**/*.cfg,/,false"
    })
    void matchesStandaloneTlcModulesAgainstTheirConfigurationPath(String include, String exclude, boolean expected)
            throws IOException {
        var model = write("src/main/tlaplus/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getIncludes().set(List.of(include));
        extension.getExcludes().set(List.of(exclude));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).hasSize(expected ? 1 : 0);
    }

    @ParameterizedTest
    @CsvSource({"experimental", "/experimental/**", "//experimental//**", "/"})
    void excludesStandaloneTlcModulesUnderAnExcludedDirectory(String pattern) throws IOException {
        var model = write("src/main/tlaplus/experimental/Stock.tla");
        Files.writeString(model, "\\* @formal.binding count int\n");
        project.getPluginManager().apply("io.github.rahulsom.formal.tlaplus");
        var extension = (TlaPlusExtension) project.getExtensions().getByName("tlaplus");
        extension.getExcludes().set(List.of(pattern));
        var bindings = (StateBindingsTask) project.getTasks().getByName("generateTlcBindings");
        assertThat(bindings.getSchemaPaths().get()).isEmpty();
    }

    @Test
    void installsLeanConventionsAndRunsLeanOnSelectedSources() throws IOException {
        write("src/main/lean/Passing.lean");

        project.getPluginManager().apply("io.github.rahulsom.formal.lean");

        var extension = (VerificationExtension) project.getExtensions().getByName("lean");
        var task = (VerificationTask) project.getTasks().getByName("leanCheck");
        var check = project.getTasks().getByName("check");

        assertThat(extension.getSourceDirectory().get())
                .isEqualTo(project.getLayout().getProjectDirectory().dir("src/main/lean"));
        assertThat(extension.getIncludes().get()).containsExactly("**/*.lean");
        assertThat(task.getSpecifications().getFiles())
                .extracting(File::getName)
                .containsExactly("Passing.lean");
        assertThat(task.getTool().get()).isEqualTo(VerificationTask.Tool.LEAN);
        assertThat(task.getJvmArguments().get()).containsExactly("-Xmx512m");
        var lean = (LeanExtension) extension;
        assertThat(lean.getVersion().get()).isEqualTo(LeanDistribution.VERSION);
        assertThat(lean.getDownloadBaseUrl().get()).isEqualTo(LeanDistribution.DEFAULT_DOWNLOAD_BASE_URL);
        assertThat(lean.distribution("4.36.0"))
                .isEqualTo(LeanDistribution.forHost().dependencyNotation("4.36.0"));
        assertThat(VerificationTask.verificationArguments(
                        VerificationTask.Tool.LEAN,
                        projectDirectory.resolve("src/main/lean/Passing.lean"),
                        projectDirectory.resolve("build/reports/lean/Passing.lean"),
                        false))
                .containsExactly(
                        projectDirectory.resolve("src/main/lean/Passing.lean").toString());
        assertThat(check.getTaskDependencies().getDependencies(check)).anyMatch(dependency -> dependency == task);
        var bindings = project.getTasks()
                .named("generateLeanBindings", StateBindingsTask.class)
                .get();
        assertThat(bindings.getFormat().get()).isEqualTo(StateBindings.Format.LEAN);
        assertThat(bindings.getBindingFiles().getFiles()).isEmpty();
        assertThat(bindings.getTaskDependencies().getDependencies(bindings)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "allium, alliumCheck, *.allium",
        "tlaplus, tlc, *.cfg",
        "alloy, alloyCheck, *.als",
        "lean, leanCheck, *.lean"
    })
    void installsConventionsAndWiresCheck(String language, String taskName, String pattern) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var task = (VerificationTask) project.getTasks().getByName(taskName);
        var check = project.getTasks().getByName("check");

        assertThat(extension.getSourceDirectory().get())
                .isEqualTo(project.getLayout().getProjectDirectory().dir("src/main/" + language));
        assertThat(extension.getIncludes().get()).isEqualTo(List.of("**/" + pattern));
        assertThat(extension.getCommandLine().get()).isEqualTo(List.of());
        assertThat(extension.getExcludes().get()).isEmpty();
        assertThat(extension.getJvmArguments().get()).containsExactly("-Xmx512m");
        assertThat(extension.getArguments().get())
                .isEqualTo(language.equals("tlaplus") ? TlcDistribution.ARGUMENTS : List.of());
        assertThat(extension.getExportStates().get()).isFalse();
        assertThat(extension.getGenerateBindings().get()).isTrue();
        assertThat(extension.getBindingPackage().isPresent()).isFalse();
        assertThat(extension.getRequireExpectations().get()).isFalse();
        assertThat(extension.getExportDirectory().get())
                .isEqualTo(project.getLayout()
                        .getBuildDirectory()
                        .dir("formal/" + language)
                        .get());
        assertThat(task.getToolDirectory().get())
                .isEqualTo(project.getLayout()
                        .getBuildDirectory()
                        .dir("tools/" + language)
                        .get());
        if (extension instanceof TlaPlusExtension tlaplus) {
            assertThat(tlaplus.getExportCounterexamples().get()).isFalse();
        }
        if (extension instanceof AlliumExtension allium) {
            assertThat(allium.getCommands().get()).containsExactly("check");
            assertThat(allium.getDownloadBaseUrl().get()).isEqualTo(AlliumDistribution.DEFAULT_DOWNLOAD_BASE_URL);
        }

        assertThat(task.getReportDirectory().get())
                .isEqualTo(project.getLayout()
                        .getBuildDirectory()
                        .dir("reports/" + language)
                        .get());
        assertThat(check.getTaskDependencies().getDependencies(check))
                .anySatisfy(dependency -> assertThat(dependency).isSameAs(task));
        var distribution = project.getConfigurations().getByName(language + "Tool");
        assertThat(distribution.isCanBeResolved()).isTrue();
        assertThat(distribution.isCanBeConsumed()).isFalse();
        assertThat(project.getRepositories()).isEmpty();
        assertThat(distribution
                        .getAttributes()
                        .getAttribute(Category.CATEGORY_ATTRIBUTE)
                        .getName())
                .isEqualTo(Category.LIBRARY);
        assertThat(distribution
                        .getAttributes()
                        .getAttribute(Usage.USAGE_ATTRIBUTE)
                        .getName())
                .isEqualTo(Usage.JAVA_RUNTIME);
        if (!language.equals("allium") && !language.equals("lean")) {
            assertThat(distribution
                            .getAttributes()
                            .getAttribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE)
                            .getName())
                    .isEqualTo(LibraryElements.JAR);
        }
    }

    @ParameterizedTest
    @CsvSource({"allium, true", "tlaplus, true", "alloy, true", "allium, false", "tlaplus, false", "alloy, false"})
    void addsSupportAtThePluginVersionRegardlessOfJavaPluginOrder(String language, boolean javaFirst) {
        project.setVersion("unrelated-consumer-version");
        if (javaFirst) {
            project.getPluginManager().apply("java");
        }
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        assertThat(project.getPluginManager().hasPlugin("java")).isEqualTo(javaFirst);
        project.getPluginManager().apply("java");
        var dependencies =
                project.getConfigurations().getByName("testImplementation").getAllDependencies();
        assertThat(dependencies).hasSize(1);
        var support = (ExternalModuleDependency) dependencies.iterator().next();
        assertThat(support.getGroup()).isEqualTo("io.github.rahulsom");
        assertThat(support.getName()).isEqualTo("formal-verification-support");
        assertThat(support.getVersionConstraint().getPreferredVersion())
                .isEqualTo(System.getProperty("formalGradleVersion"));
        assertThat(support.getVersionConstraint().getRequiredVersion()).isEmpty();
    }

    @Test
    void installsSupportOnlyOnceWhenSeveralVerifierPluginsAreApplied() {
        for (var language : List.of("allium", "tlaplus", "alloy", "lean")) {
            project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        }
        project.getPluginManager().apply("java");
        assertThat(project.getConfigurations().getByName("testImplementation").getAllDependencies())
                .hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"Analyse,analyse", "Plan,plan", "Parse,parse"})
    void registersIndependentOptInAlliumCommands(String suffix, String command) throws IOException {
        write("src/main/allium/Stock.allium");
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var extension = project.getExtensions().getByType(AlliumExtension.class);
        extension.getCommands().set(List.of("check", "analyse"));
        extension.getExportStates().set(true);
        var task = (VerificationTask) project.getTasks().getByName("allium" + suffix);
        var check = project.getTasks().getByName("check");
        assertThat(task.getAlliumCommands().get()).containsExactly(command);
        assertThat(task.getVerifyAlliumSnapshots().get()).isFalse();
        assertThat(task.getSpecifications().getFiles())
                .extracting(File::getName)
                .containsExactly("Stock.allium");
        assertThat(task.getExportStates().get()).isFalse();
        assertThat(task.getReportDirectory().get().getAsFile().toPath())
                .isEqualTo(projectDirectory.resolve("build/reports/allium" + suffix));
        assertThat(task.getExportDirectory().get().getAsFile().toPath())
                .isEqualTo(projectDirectory.resolve("build/formal/allium" + suffix));
        assertThat(check.getTaskDependencies().getDependencies(check)).noneMatch(dependency -> dependency == task);
    }

    @ParameterizedTest
    @CsvSource({"allium,Allium", "tlaplus,Tlc", "alloy,Alloy"})
    void derivesSchemaPackagesFromTheFinalGroupAndAllowsAnOverride(String language, String suffix) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var generation = (StateBindingsTask) project.getTasks().getByName("generate" + suffix + "Bindings");
        assertThat(generation.getBindingPackage().get()).isEqualTo("formal.generated." + language);
        project.setGroup("org.example");
        assertThat(generation.getBindingPackage().get()).isEqualTo("org.example");
        for (var group : List.of(
                "not-a-java.package",
                "org.example.record",
                "org.example.var",
                "org.example.yield",
                "org.example.sealed",
                "org.example.permits")) {
            project.setGroup(group);
            assertThat(generation.getBindingPackage().get())
                    .as("fallback for group %s", group)
                    .isEqualTo("formal.generated." + language);
        }
        extension.getBindingPackage().set("explicit.bindings");
        assertThat(generation.getBindingPackage().get()).isEqualTo("explicit.bindings");
    }

    @ParameterizedTest
    @CsvSource({
        "allium,allium,true", "tlaplus,cfg,true", "alloy,als,true",
        "allium,allium,false", "tlaplus,cfg,false", "alloy,als,false"
    })
    void exportsJavaBindingInputsByDefaultAndAllowsOptingOut(String language, String extension, boolean javaFirst)
            throws IOException {
        write("src/main/" + language + "/Stock." + extension);
        write("src/main/" + language + "/Stock.bindings");
        if (language.equals("tlaplus")) write("src/main/tlaplus/Stock.tla");
        if (!language.equals("tlaplus")) write("src/main/" + language + "/Stock.export");
        if (javaFirst) project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        project.getPluginManager().apply("java");
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        var testing = project.getTasks().getByName("test");
        assertThat(testing.getTaskDependencies().getDependencies(testing))
                .anySatisfy(task ->
                        assertThat(task.getName()).isEqualTo(language.equals("tlaplus") ? "tlc" : language + "Check"));
        assertThat(configuration.getExportStates().get()).isTrue();
        configuration.getExportStates().set(false);
        assertThat(configuration.getExportStates().get()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"allium,alliumCheck,allium", "tlaplus,tlc,cfg", "alloy,alloyCheck,als"})
    void automaticExportsFollowThePrimaryTasksLauncherAndPreserveOverrides(
            String language, String taskName, String extension) throws IOException {
        write("src/main/" + language + "/Stock." + extension);
        write("src/main/" + language + "/Stock.bindings");
        if (language.equals("tlaplus")) write("src/main/tlaplus/Stock.tla");
        if (!language.equals("tlaplus")) write("src/main/" + language + "/Stock.export");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        var verifier = (VerificationTask) project.getTasks().getByName(taskName);
        var testing = project.getTasks().getByName("test");

        verifier.getCommandLine().set(List.of("local-verifier"));
        assertThat(configuration.getExportStates().get()).isFalse();
        assertThat(verifier.getExportStates().get()).isFalse();
        assertThat(testing.getTaskDependencies().getDependencies(testing)).noneMatch(task -> task == verifier);

        configuration.getCommandLine().set(List.of("extension-verifier"));
        verifier.getCommandLine().set(List.of());
        assertThat(configuration.getExportStates().get()).isTrue();
        assertThat(verifier.getExportStates().get()).isTrue();
        assertThat(testing.getTaskDependencies().getDependencies(testing))
                .anySatisfy(task -> assertThat(task).isSameAs(verifier));

        configuration.getExportStates().set(false);
        assertThat(verifier.getExportStates().get()).isFalse();
        verifier.getCommandLine().set(List.of("local-verifier"));
        configuration.getExportStates().set(true);
        assertThat(verifier.getExportStates().get()).isTrue();
        verifier.getExportStates().set(false);
        assertThat(verifier.getExportStates().get()).isFalse();
        assertThat(testing.getTaskDependencies().getDependencies(testing)).noneMatch(task -> task == verifier);
        var arguments = ((org.gradle.api.tasks.testing.Test) testing)
                .getJvmArgumentProviders().stream()
                        .filter(ExportedStatesArguments.class::isInstance)
                        .map(ExportedStatesArguments.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertThat(arguments.asArguments()).isEmpty();

        if (configuration instanceof TlaPlusExtension tlaplus) {
            tlaplus.getExportCounterexamples().set(true);
            verifier.getExportCounterexamples().set(false);
            assertThat(testing.getTaskDependencies().getDependencies(testing)).noneMatch(task -> task == verifier);
            assertThat(arguments.asArguments()).isEmpty();
            tlaplus.getExportCounterexamples().set(false);
            verifier.getExportCounterexamples().set(true);
        } else {
            configuration.getExportStates().set(false);
            verifier.getExportStates().set(true);
        }
        verifier.getExportDirectory()
                .set(project.getLayout().getBuildDirectory().dir("task-exports"));
        assertThat(testing.getTaskDependencies().getDependencies(testing))
                .anySatisfy(task -> assertThat(task).isSameAs(verifier));
        assertThat(arguments.asArguments())
                .containsExactly(
                        "-Dformal." + language + ".exportDirectory=" + projectDirectory.resolve("build/task-exports"));
    }

    @ParameterizedTest
    @CsvSource({
        "allium,allium,no-schema", "tlaplus,cfg,no-schema", "alloy,als,no-schema",
        "allium,allium,no-java", "tlaplus,cfg,no-java", "alloy,als,no-java",
        "allium,allium,custom", "tlaplus,cfg,custom", "alloy,als,custom",
        "allium,allium,disabled", "tlaplus,cfg,disabled", "alloy,als,disabled"
    })
    void keepsUnconsumedAndCustomExportsOptIn(String language, String extension, String mode) throws IOException {
        write("src/main/" + language + "/Stock." + extension);
        if (!mode.equals("no-schema")) write("src/main/" + language + "/Stock.bindings");
        if (language.equals("tlaplus")) write("src/main/tlaplus/Stock.tla");
        if (!language.equals("tlaplus")) write("src/main/" + language + "/Stock.export");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        if (!mode.equals("no-java")) project.getPluginManager().apply("java");
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        if (mode.equals("custom")) configuration.getCommandLine().set(List.of("local-verifier"));
        if (mode.equals("disabled")) configuration.getGenerateBindings().set(false);
        assertThat(configuration.getExportStates().get()).isFalse();
    }

    @Test
    void doesNotAutomaticallyRequireMissingAlliumExportPlans() throws IOException {
        write("src/main/allium/Stock.allium");
        write("src/main/allium/Stock.bindings");
        write("src/main/allium/Stock.export");
        write("src/main/allium/Other.allium");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var configuration = project.getExtensions().getByType(AlliumExtension.class);
        assertThat(configuration.getExportStates().get()).isFalse();
        configuration.getExportStates().set(true);
        assertThat(configuration.getExportStates().get()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"allium,allium,--,Allium", "alloy,als,//,Alloy"})
    void keepsMalformedExportDeclarationsEligibleForValidation(
            String language, String extension, String comment, String suffix) throws IOException {
        Files.writeString(
                write("src/main/" + language + "/Stock." + extension),
                comment + " @formal.binding count string\n" + comment + " @formal.export\n");
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var configuration = (VerificationExtension) project.getExtensions().getByName(language);
        assertThat(configuration.getExportStates().get()).isTrue();
        configuration.getExportStates().set(false);
        assertThat(configuration.getExportStates().get()).isFalse();
        var generation = (StateBindingsTask) project.getTasks().getByName("generate" + suffix + "Bindings");
        assertThat(generation.getPrimarySchemaPaths().get()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "tlaplus, https://github.com/tlaplus/tlaplus/releases/download",
        "allium, https://github.com/juxt/allium-tools/releases/download",
        "alloy, https://repo.maven.apache.org/maven2/",
        "lean, https://github.com/leanprover/lean4/releases/download"
    })
    void configuresUpstreamOrMirrorRepositoriesOnlyWhenRequested(String language, String upstream) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        extension.repository();
        var repository = project.getRepositories().getByName(language + "Releases");
        var actual = repository instanceof IvyArtifactRepository ivy
                ? ivy.getUrl()
                : ((MavenArtifactRepository) repository).getUrl();
        assertThat(actual.toString()).isEqualTo(upstream);
    }

    @ParameterizedTest
    @CsvSource({"tlaplus", "allium", "alloy", "lean"})
    void rejectsHttpMirrorsBeforeRegisteringARepository(String language) {
        project.getPluginManager().apply("io.github.rahulsom.formal." + language);
        var extension = (VerificationExtension) project.getExtensions().getByName(language);
        var error = catchThrowable(() -> extension.repository("http://artifacts.example.com/releases"));
        assertThat(error).isInstanceOf(GradleException.class);
        assertThat(error.getMessage()).contains("HTTPS or file");
        assertThat(project.getRepositories()).isEmpty();
    }

    @Test
    void alliumMirrorAlsoProvidesChecksumsAndAllowsAnOverride() {
        project.getPluginManager().apply("io.github.rahulsom.formal.allium");
        var extension = project.getExtensions().getByType(AlliumExtension.class);
        extension.repository("https://artifacts.example.com/allium");
        assertThat(extension.getDownloadBaseUrl().get()).isEqualTo("https://artifacts.example.com/allium");
        extension.getDownloadBaseUrl().set("https://checksums.example.com/allium");
        assertThat(extension.getDownloadBaseUrl().get()).isEqualTo("https://checksums.example.com/allium");
    }

    @Test
    void leanMirrorAndVersionAreConfigurable() {
        project.getPluginManager().apply("io.github.rahulsom.formal.lean");
        var extension = project.getExtensions().getByType(LeanExtension.class);

        extension.repository("https://artifacts.example.com/lean");
        assertThat(extension.getDownloadBaseUrl().get()).isEqualTo("https://artifacts.example.com/lean");
        extension.getVersion().set("4.36.0");
        assertThat(extension.getVersion().get()).isEqualTo("4.36.0");

        var repository = project.getRepositories().getByName("leanReleases");
        assertThat(repository).isInstanceOf(org.gradle.api.artifacts.repositories.IvyArtifactRepository.class);
    }

    @Test
    void filtersSourcesByLanguageAndByTheConfiguredPatterns() throws IOException {
        var directory = project.getLayout().getProjectDirectory().dir("models");
        var selected = write("models/selected/Included.als");
        write("models/selected/Ignored.als");
        write("models/selected/Readme.txt");
        write("models/other/Outside.als");

        var matching =
                VerifierSources.matching(directory, "**/*.als", List.of("selected/**"), List.of("**/Ignored.als"));

        assertThat(matching.getFiles()).isEqualTo(Set.of(selected.toFile()));
    }

    @Test
    void onlyTlcConfigurationsWithASiblingModuleRequireTheJar() throws IOException {
        write("models/nested/Counter.cfg");
        write("models/Counter.tla");
        assertThat(needsTlcJar()).isFalse();

        write("models/nested/Counter.tla");
        assertThat(needsTlcJar()).isTrue();
    }

    private boolean needsTlcJar() {
        return project.getProviders()
                .of(VerifierSources.class, spec -> {
                    var parameters = spec.getParameters();
                    parameters
                            .getDirectory()
                            .set(project.getLayout().getProjectDirectory().dir("models"));
                    parameters.getFilePattern().set("**/*.cfg");
                    parameters.getIncludes().set(List.of("**"));
                    parameters.getExcludes().set(List.of());
                    parameters.getRequiresTlcModule().set(true);
                })
                .get();
    }

    private Path write(String path) throws IOException {
        Path file = projectDirectory.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "fixture");
    }
}
