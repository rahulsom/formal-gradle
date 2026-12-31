package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.rahulsom.formal.support.StateTable;
import io.github.rahulsom.formal.support.TlcStates;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.ParameterizedType;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import javax.tools.ToolProvider;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Execution(ExecutionMode.CONCURRENT)
class VerificationPluginTest {
    private static final Path TEST_KIT_HOME = Path.of(System.getProperty("formalGradleTestKitHome"));

    @TempDir
    Path temporaryDirectory;

    private Path project;

    @BeforeEach
    void createConsumer() throws IOException {
        project = Files.createDirectory(temporaryDirectory.resolve("consumer project"))
                .toRealPath();
        @Language("kotlin")
        String settings = """
            rootProject.name = "verification-consumer"
            """;
        Files.writeString(project.resolve("settings.gradle.kts"), settings);
        appendExample("apply-local-plugins.gradle.kts", "build.gradle.kts");
    }

    @Test
    void loadsPluginsAndSupportFromAnIncludedBuildAndPublishedArtifacts() throws IOException {
        String pluginVersion = System.getProperty("formalGradleVersion");
        Path checkout = Path.of(System.getProperty("formalGradleCheckoutDir"));
        Path includedBuild = Files.createDirectory(project.resolveSibling("formal-gradle"));
        Path pluginBuild = Files.createDirectory(includedBuild.resolve("plugin"));
        Path docsBuild = Files.createDirectory(includedBuild.resolve("docs"));
        Files.copy(checkout.resolve("settings.gradle.kts"), includedBuild.resolve("settings.gradle.kts"));
        Files.copy(checkout.resolve("plugin/build.gradle.kts"), pluginBuild.resolve("build.gradle.kts"));
        Files.copy(checkout.resolve("docs/build.gradle.kts"), docsBuild.resolve("build.gradle.kts"));
        Files.copy(checkout.resolve("build.gradle.kts"), includedBuild.resolve("build.gradle.kts"));
        var catalog = includedBuild.resolve("gradle/libs.versions.toml");
        Files.createDirectories(catalog.getParent());
        Files.copy(checkout.resolve("gradle/libs.versions.toml"), catalog);
        Files.copy(checkout.resolve(".editorconfig"), includedBuild.resolve(".editorconfig"));
        var formattingConfig = includedBuild.resolve("config/spotless/xml.prefs");
        Files.createDirectories(formattingConfig.getParent());
        Files.copy(checkout.resolve("config/spotless/xml.prefs"), formattingConfig);
        var supportBuild = Files.createDirectories(includedBuild.resolve("formal-verification-support"));
        Files.copy(
                checkout.resolve("formal-verification-support/build.gradle.kts"),
                supportBuild.resolve("build.gradle.kts"));
        for (var module : List.of("plugin", "formal-verification-support")) {
            try (var paths = Files.walk(checkout.resolve(module + "/src/main"))) {
                for (var source : paths.filter(Files::isRegularFile).toList()) {
                    var copy = includedBuild.resolve(checkout.relativize(source));
                    Files.createDirectories(copy.getParent());
                    Files.copy(source, copy);
                }
            }
        }

        try (var settings = resource("examples/include-build.settings.gradle.kts")) {
            Files.copy(settings, project.resolve("settings.gradle.kts"), StandardCopyOption.REPLACE_EXISTING);
        }
        useSupportLibrary(false);
        BuildResult local = runnerFor(project, "check", "verifyStates").build();
        assertVerifiersRegistered(local);
        assertOutcome(local, ":verifyStates", SUCCESS);

        @Language("kotlin")
        String fixturePublication = """

            extensions.configure<PublishingExtension> {
                repositories {
                    maven {
                        name = "fixture"
                        url = uri(layout.buildDirectory.dir("fixture-plugin-repository").get().asFile)
                    }
                }
            }
            """;
        Files.writeString(pluginBuild.resolve("build.gradle.kts"), fixturePublication, StandardOpenOption.APPEND);
        Files.writeString(
                supportBuild.resolve("build.gradle.kts"),
                fixturePublication.replace(
                        "layout.buildDirectory.dir(\"fixture-plugin-repository\")",
                        "rootProject.layout.buildDirectory.dir(\"fixture-support-repository\")"),
                StandardOpenOption.APPEND);
        runnerFor(
                        includedBuild,
                        ":plugin:publishAllPublicationsToFixtureRepository",
                        ":formal-verification-support:publishAllPublicationsToFixtureRepository",
                        "-PreleaseVersion=" + pluginVersion)
                .build();

        var stagedModule = includedBuild.resolve(
                "build/fixture-support-repository/io/github/rahulsom/formal-verification-support/" + pluginVersion);
        try (var files = Files.walk(includedBuild)) {
            var poms = files.filter(path -> path.toString().endsWith(".pom")).toList();
            assertThat(poms)
                    .as(() -> "Missing publication under " + stagedModule + "; staged POMs: " + poms)
                    .anySatisfy(path -> assertThat(path.getParent()).isEqualTo(stagedModule));
        }

        @Language("kotlin")
        String publishedConsumerSettings = """
            pluginManagement {
                repositories {
                    maven { url = uri("../formal-gradle/plugin/build/fixture-plugin-repository") }
                    maven { url = uri("../formal-gradle/build/fixture-support-repository") }
                    mavenCentral()
                }
            }
            rootProject.name = "verification-consumer"
            """;
        Files.writeString(project.resolve("settings.gradle.kts"), publishedConsumerSettings);
        try (var example = resource("examples/apply-plugins.gradle.kts")) {
            String build = new String(example.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("\"VERSION\"", "\"" + pluginVersion + "\"");
            Files.writeString(project.resolve("build.gradle.kts"), build);
        }
        appendExample("tool-versions.gradle.kts", "build.gradle.kts");

        useSupportLibrary(true);
        BuildResult published =
                runnerFor(project, "clean", "check", "verifyStates").build();
        assertVerifiersRegistered(published);
        assertOutcome(published, ":verifyStates", SUCCESS);
        assertOutcome(runnerFor(project, "verifyStates", "--offline").build(), ":verifyStates", SUCCESS);
        // A packaged plugin must locate its forked runner from its own JAR, not the source tree.
        useUpstreamRepositories();
        fixture("Passing.als", "src/main/alloy/Packaged.als");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\nalloy { requireExpectations.set(true) }\n",
                StandardOpenOption.APPEND);
        assertOutcome(runnerFor(project, "alloyCheck").build(), ":alloyCheck", SUCCESS);
        runnerFor(
                        includedBuild,
                        ":formal-verification-support:publishAllPublicationsToFixtureRepository",
                        "-PreleaseVersion=0.0.1")
                .build();
        appendExample("support-library.gradle.kts", "build.gradle.kts");
        var overridden = runnerFor(
                        project,
                        "verifyStates",
                        "dependencyInsight",
                        "--configuration",
                        "testRuntimeClasspath",
                        "--dependency",
                        "formal-verification-support")
                .build();
        assertOutcome(overridden, ":verifyStates", SUCCESS);
        assertThat(overridden.getOutput().replace("\r\n", "\n"))
                .as(overridden::getOutput)
                .contains("io.github.rahulsom:formal-verification-support:0.0.1\n");
        var pom = Files.readString(supportBuild.resolve("build/publications/nebula/pom-default.xml"));
        assertThat(pom).as(pom).contains("<groupId>io.github.rahulsom</groupId>");
        assertThat(pom).as(pom).contains("<artifactId>formal-verification-support</artifactId>");
        assertThat(pom).as(pom).doesNotContain("<artifactId>gradle-api</artifactId>");
        assertThat(pom).as(pom).doesNotContain("<artifactId>junit");
    }

    @Test
    void independentAlloyAndAlliumEnginesAgreeOnEveryFiniteDecision() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins {
                    id("io.github.rahulsom.formal.allium")
                    id("io.github.rahulsom.formal.alloy")
                }
                allium { repository(); exportStates.set(true) }
                alloy { repository(); exportStates.set(true) }
                """);
        fixture("Semantics.allium", "src/main/allium/Semantics.allium");
        fixture("Semantics.als", "src/main/alloy/Semantics.als");
        Files.writeString(project.resolve("src/main/allium/Semantics.export"), """
                input x x
                input y y
                input mode mode
                initial result false
                output allowed result
                coverage result
                """);
        Files.writeString(project.resolve("src/main/alloy/Semantics.export"), """
                input x Flag
                input y Flag
                input mode Mode
                output allowed allowed
                map x On=TRUE Off=FALSE
                map y On=TRUE Off=FALSE
                map mode Red=red Blue=blue Green=green
                """);
        runner("check", "--configuration-cache").build();
        var columns = List.of("x", "y", "mode", "allowed");
        var allium = StateTable.read(project.resolve("build/formal/allium/Semantics.states.tsv"), columns);
        var alloy = StateTable.read(project.resolve("build/formal/alloy/Semantics.states.tsv"), columns);
        assertThat(allium).hasSize(12);
        assertThat(alloy).hasSize(12);
        assertThat(new HashSet<>(allium)).hasSize(12);
        assertThat(new HashSet<>(alloy)).isEqualTo(new HashSet<>(allium));
        for (var row : allium) {
            var x = row.get("x").equals("TRUE");
            var y = row.get("y").equals("TRUE");
            var expected = switch (row.get("mode")) {
                case "red" -> x && y;
                case "blue" -> x || y;
                case "green" -> !x || y;
                default -> throw new AssertionError(row);
            };
            assertThat(row.get("allowed")).as(row::toString).isEqualTo(expected ? "TRUE" : "FALSE");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cachesTlcReportsAndExportsAndInvalidatesThemWhenAnImportedModuleChanges(boolean overrideSource)
            throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                tlaplus { repository(); exportStates.set(true) }
                val overlappingOutputs = providers.gradleProperty("overlappingOutputs").isPresent
                tasks.named<com.github.rahulsom.formal.VerificationTask>("tlc") {
                    if (%s) {
                        val models = layout.projectDirectory.dir("alternate-models")
                        sourceDirectory.set(models)
                        specifications.setFrom(models.file("Counter.cfg"))
                    }
                    if (overlappingOutputs) exportDirectory.set(reportDirectory.dir("exports"))
                }
                """.formatted(overrideSource));
        if (overrideSource) {
            fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
            fixture("Passing.cfg", "src/main/tlaplus/Counter.cfg");
        }
        var source = Files.createDirectories(project.resolve(overrideSource ? "alternate-models" : "src/main/tlaplus"));
        var helper = source.resolve("Bounds.tla");
        writeTlaModel(helper, "---- MODULE Bounds ----\nMaximum == 1\n====\n");
        writeTlaModel(source.resolve("Counter.tla"), """
                ---- MODULE Counter ----
                EXTENDS Naturals, Bounds
                VARIABLE count
                Init == count = 0
                Next == count' = 1
                Safe == count <= Maximum
                Live == []<>(count >= 0)
                ====
                """);
        writeTlcConfig(source.resolve("Counter.cfg"), "INIT Init\nNEXT Next\nINVARIANT Safe\nPROPERTY Live\n");
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """

            buildCache { local { directory = file(".gradle/verification-cache") } }
            """, StandardOpenOption.APPEND);
        var check = runner("tlc", "--build-cache", "--configuration-cache", "--info");
        var first = check.build();
        assertOutcome(first, ":tlc", SUCCESS);
        assertOutputContains(first, "0/1 Counter.cfg", "TLC Counter.cfg: Progress(", "[0/2 queued]");
        assertThat(first.getOutput()).doesNotContain("TLC checked");
        var report = report("tlaplus/Counter.cfg/verification.log");
        var dump = project.resolve("build/formal/tlaplus/Counter.states.dump");
        var originalLog = Files.readString(report);
        var originalDump = Files.readString(dump);
        var unchanged = check.build();
        assertOutcome(unchanged, ":tlc", TaskOutcome.UP_TO_DATE);
        assertOutputContains(unchanged, "Reusing configuration cache.");

        Files.delete(report);
        Files.delete(dump);
        assertOutcome(check.build(), ":tlc", TaskOutcome.FROM_CACHE);
        assertThat(Files.readString(report)).isEqualTo(originalLog);
        assertThat(Files.readString(dump)).isEqualTo(originalDump);

        var invalidOutputs =
                runner("tlc", "--build-cache", "-PoverlappingOutputs").buildAndFail();
        assertOutputContains(invalidOutputs, "reportDirectory and exportDirectory must not overlap");
        assertThat(Files.readString(report)).isEqualTo(originalLog);

        writeTlaModel(helper, "---- MODULE Bounds ----\nMaximum == 0\n====\n");
        var changed = check.buildAndFail();
        assertOutputContains(changed, "Reusing configuration cache.", "TLC checked 1 configuration (1 failed)");
        assertOutcome(changed, ":tlc", FAILED);
        assertReportContains("tlaplus/Counter.cfg", "Invariant Safe is violated");
        assertThat(hasFiles(project.resolve("build/formal/tlaplus"))).isFalse();
    }

    @Test
    void distinguishesFlatTlcSelectionsWithTheSameFilename() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                tlaplus { repository() }
                val selected = providers.gradleProperty("case").getOrElse("safe")
                tasks.named<com.github.rahulsom.formal.VerificationTask>("tlc") {
                    specifications.setFrom(layout.projectDirectory.file("src/main/tlaplus/$selected/Counter.cfg"))
                }
                """);
        for (var name : List.of("safe", "unsafe")) {
            fixture("Counter.tla", "src/main/tlaplus/" + name + "/Counter.tla");
            fixture("Passing.cfg", "src/main/tlaplus/" + name + "/Counter.cfg");
        }
        var unsafe = project.resolve("src/main/tlaplus/unsafe/Counter.tla");
        Files.writeString(unsafe, Files.readString(unsafe).replace("n <= 1", "n <= 0"));

        var safe = runner("tlc", "--no-build-cache", "--configuration-cache");
        assertOutcome(safe.build(), ":tlc", SUCCESS);
        assertOutcome(safe.build(), ":tlc", TaskOutcome.UP_TO_DATE);
        var failed = runner("tlc", "--no-build-cache", "--configuration-cache", "-Pcase=unsafe")
                .buildAndFail();
        assertOutcome(failed, ":tlc", FAILED);
        assertReportContains("tlaplus/unsafe/Counter.cfg", "Invariant Bounded is violated");
    }

    @Test
    void rerunsTlcWhenAGroupedConfigurationResolvesAnExternalModule() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                tlaplus {
                    repository()
                    sourceDirectory.set(layout.projectDirectory.dir("models/Counter"))
                }
                """);
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """

                buildCache { local { directory = file(".gradle/verification-cache") } }
                """, StandardOpenOption.APPEND);
        fixture("Counter.tla", "models/Counter.tla");
        fixture("Passing.cfg", "models/Counter/Regression.cfg");

        var check = runner("tlc", "--build-cache", "--configuration-cache");
        assertOutcome(check.build(), ":tlc", SUCCESS);
        assertOutcome(check.build(), ":tlc", SUCCESS);

        var module = project.resolve("models/Counter.tla");
        Files.writeString(module, Files.readString(module).replace("n <= 1", "n <= 0"));
        assertOutcome(check.buildAndFail(), ":tlc", FAILED);
        assertReportContains("tlaplus/Regression.cfg", "Invariant Bounded is violated");
    }

    @Test
    void rerunsTlcWhenJvmOptionsAreRemoved() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                tlaplus { repository() }
                """);
        fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
        fixture("Passing.cfg", "src/main/tlaplus/Counter.cfg");
        var environment = new HashMap<>(System.getenv());
        List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach(environment::remove);
        var injected = new HashMap<>(environment);
        injected.put("JAVA_TOOL_OPTIONS", "-Dformal.test.injected=true");

        var check = runner("tlc", "--no-build-cache", "--configuration-cache");
        assertOutcome(check.withEnvironment(injected).build(), ":tlc", SUCCESS);
        assertOutcome(check.build(), ":tlc", SUCCESS);
        assertReportContains("tlaplus/Counter.cfg", "-Dformal.test.injected=true");

        assertOutcome(check.withEnvironment(environment).build(), ":tlc", SUCCESS);
        assertThat(Files.readString(report("tlaplus/Counter.cfg/verification.log")))
                .doesNotContain("-Dformal.test.injected=true");
        assertOutcome(check.build(), ":tlc", TaskOutcome.UP_TO_DATE);
    }

    @ParameterizedTest
    @CsvSource({"tlaplus,tlc", "alloy,alloyCheck", "allium,alliumCheck"})
    void publishesExportsOnlyForSuccessfulCurrentModels(String language, String task) throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.%s") }
                %s { repository(); exportStates.set(true) }
                """.formatted(language, language));
        writeLifecycleModel(language, true);
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        var exports = project.resolve("build/formal/" + language);
        assertThat(hasFiles(exports)).isTrue();
        writeLifecycleModel(language, false);
        assertOutcome(runner(task, "--configuration-cache").buildAndFail(), ":" + task, FAILED);
        assertThat(hasFiles(exports))
                .as("Failed verification must discard all exported evidence")
                .isFalse();
        writeLifecycleModel(language, true);
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        assertThat(hasFiles(exports)).isTrue();
        var source = project.resolve("src/main/" + language);
        try (var files = Files.list(source)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var old = language.equals("tlaplus") ? "Counter" : "Stock";
                var renamed = file.resolveSibling(file.getFileName().toString().replace(old, "Renamed"));
                Files.writeString(renamed, Files.readString(file).replace(old, "Renamed"));
                Files.delete(file);
            }
        }
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        try (var files = Files.walk(exports)) {
            var published = files.filter(Files::isRegularFile).toList();
            assertThat(published).hasSize(1);
            assertThat(published.get(0).getFileName().toString()).startsWith("Renamed.");
        }
        try (var files = Files.walk(source)) {
            for (var file : files.filter(Files::isRegularFile).toList()) Files.delete(file);
        }
        var deleted = runner(task, "--configuration-cache").build();
        assertThat(List.of(SUCCESS, NO_SOURCE))
                .as(deleted::getOutput)
                .contains(deleted.task(":" + task).getOutcome());
        assertThat(hasFiles(exports))
                .as("Deleting the last specification must remove its exports")
                .isFalse();
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, NO_SOURCE);
        writeLifecycleModel(language, true);
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\n" + language + " { exportStates.set(false) }\n",
                StandardOpenOption.APPEND);
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        assertThat(hasFiles(exports)).isFalse();
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\n" + language + " { exportStates.set(true) }\n",
                StandardOpenOption.APPEND);
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        assertThat(hasFiles(exports)).isTrue();
    }

    private void writeLifecycleModel(String language, boolean passing) throws IOException {
        var source = Files.createDirectories(project.resolve("src/main/" + language));
        switch (language) {
            case "tlaplus" -> {
                fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
                fixture(passing ? "Passing.cfg" : "Failing.cfg", "src/main/tlaplus/Counter.cfg");
            }
            case "alloy" -> {
                writeAlloyModel(source.resolve("Stock.als"), """
                        one sig Item {}
                        pred Export { some Item }
                        assert Empty { no Item }
                        run Export for 1 expect 1
                        check Empty for 1 expect %s
                        """.formatted(passing ? "1" : "0"));
                Files.writeString(source.resolve("Stock.export"), "constant value verified\n");
            }
            case "allium" -> {
                fixture("Snapshot.allium", "src/main/allium/Stock.allium");
                Files.writeString(
                        source.resolve("Stock.export"),
                        "initial phase inputs\ninitial passed false\ninput veto veto\noutput passed passed\ncoverage passed\n");
                if (!passing)
                    Files.writeString(
                            source.resolve("Stock.export"),
                            "\nwitness Impossible veto=true,passed=true\n",
                            StandardOpenOption.APPEND);
            }
            default -> throw new IllegalArgumentException(language);
        }
    }

    private static boolean hasFiles(Path directory) throws IOException {
        if (!Files.exists(directory)) return false;
        try (var files = Files.walk(directory)) {
            return files.anyMatch(Files::isRegularFile);
        }
    }

    @Test
    void skipsAllVerifiersWhenThereAreNoMatchingSources() {
        BuildResult result = runner("check", "--offline").build();

        assertVerifiersRegistered(result);
        assertThat(project.resolve("build/reports")).doesNotExist();
        assertThat(project.resolve("build/tools")).doesNotExist();
    }

    @Test
    void resolvesAndRunsAllThreeVerifiersAndReusesTheToolsOffline() throws IOException {
        appendExample("tool-repositories.gradle.kts", "build.gradle.kts");
        BuildResult empty = runner("check", "--configuration-cache").build();
        assertOutcome(empty, ":tlc", NO_SOURCE);
        assertOutcome(empty, ":alloyCheck", NO_SOURCE);

        writePassingSpecifications();

        assertThat(project.resolve("build/tools")).doesNotExist();
        BuildResult online = runner("check", "--configuration-cache").build();
        assertVerificationSucceeded(online);
        assertOutputContains(online, "Verifying Allium 3.10.0 checksum from");
        assertThat(project.resolve("build/tools/tlaplus")).doesNotExist();
        assertThat(project.resolve("build/tools/alloy")).doesNotExist();
        assertThat(alliumLauncher()).isExecutable();
        assertThat(report("alloy/orders/Orders.als/results/receipt.json")).isRegularFile();

        BuildResult cached = runner("check", "--configuration-cache").build();
        for (var task : List.of(":tlc", ":alloyCheck", ":alliumCheck")) {
            assertOutcome(cached, task, TaskOutcome.UP_TO_DATE);
        }
        assertOutputContains(cached, "Reusing configuration cache.");
        assertThat(cached.getOutput()).as(cached::getOutput).doesNotContain("Verifying Allium ");

        // Use the same provisioned tools for rejected inputs and keep checking after each failure.
        fixture("UnusedEntity.allium", "src/main/allium/orders/Orders.allium");
        fixture("Valid.allium", "src/main/allium/orders/Second.allium");
        fixture("Failing.cfg", "src/main/tlaplus/models/Counter.cfg");
        fixture("Failing.als", "src/main/alloy/orders/Orders.als");
        BuildResult offline = runner("check", "--offline", "--continue", "--configuration-cache")
                .buildAndFail();

        assertThat(offline.getOutput()).as(offline::getOutput).doesNotContain("Verifying Allium ");
        assertOutcome(offline, ":alliumCheck", FAILED);
        assertOutcome(offline, ":tlc", FAILED);
        assertOutcome(offline, ":alloyCheck", FAILED);
        assertOutputContains(offline, "Orders.allium failed", "Counter.cfg failed", "Orders.als failed");
        assertReportContains("allium/orders/Orders.allium", "allium.entity.unused");
        assertReportContains("allium/orders/Second.allium", "\"diagnostics\": []");
        assertReportContains("tlaplus/models/Counter.cfg", "Invariant AlwaysZero is violated");
        assertReportContains("alloy/orders/Orders.als", "satisfied against expectation");

        try (var files = Files.list(project.resolve("src/main/tlaplus/models"))) {
            assertThat(files.map(path -> path.getFileName().toString()).sorted().toList())
                    .isEqualTo(List.of("Counter.cfg", "Counter.tla"));
        }
    }

    @Test
    void runsDocumentedRuntimeOptionsAndCustomTaskDirectories() throws IOException {
        try (var build = resource("examples/task-directories.gradle.kts")) {
            Files.copy(build, project.resolve("build.gradle.kts"), StandardCopyOption.REPLACE_EXISTING);
        }
        appendExample("tool-repositories.gradle.kts", "build.gradle.kts");
        appendExample("runtime-options.gradle.kts", "build.gradle.kts");
        writePassingSpecifications();

        var result = runner("check", "--configuration-cache").build();
        assertOutcome(result, ":tlc", SUCCESS);
        assertOutcome(result, ":alloyCheck", SUCCESS);
        assertOutcome(result, ":alliumCheck", SUCCESS);
        var reports = project.resolve("build/verification-reports");
        assertThat(Files.readString(reports.resolve("tlc/models/Counter.cfg/verification.log")))
                .contains("No error has been found");
        assertThat(Files.readString(reports.resolve("alloyCheck/orders/Orders.als/verification.log")))
                .contains("SAT");
        assertThat(Files.readString(reports.resolve("alliumCheck/orders/Orders.allium/verification.log")))
                .contains("\"diagnostics\": []");
        assertThat(project.resolve("build/verifier-cache/alliumCheck/3.10.0")).isDirectory();
        for (var language : List.of("allium", "tlaplus", "alloy")) {
            assertThat(project.resolve("build/reports/" + language)).doesNotExist();
        }
        assertThat(project.resolve("build/tools")).doesNotExist();

        var cached = runner("check", "--configuration-cache", "--offline").build();
        assertOutcome(cached, ":tlc", SUCCESS);
        assertOutcome(cached, ":alloyCheck", SUCCESS);
        assertOutcome(cached, ":alliumCheck", SUCCESS);
    }

    @Test
    void runsTheVersionsDeclaredOnTheToolConfigurations() throws IOException {
        useUpstreamRepositories();
        appendExample("tool-versions.gradle.kts", "build.gradle.kts");
        writePassingSpecifications();

        BuildResult result = runner("check").build();

        assertVerificationSucceeded(result);
        assertOutputContains(result, "Verifying Allium 3.9.0 checksum from");
        assertThat(project.resolve("build/tools/allium/3.9.0")).isDirectory();
        assertThat(project.resolve("build/tools/allium/3.10.0")).doesNotExist();

        fixture("Failing.cfg", "src/main/tlaplus/models/Counter.cfg");
        BuildResult failedTlc = runner("tlc", "--offline").buildAndFail();
        assertOutcome(failedTlc, ":tlc", FAILED);
        assertReportContains("tlaplus/models/Counter.cfg", "Invariant AlwaysZero is violated");
        try (var files = Files.list(project.resolve("src/main/tlaplus/models"))) {
            assertThat(files.map(path -> path.getFileName().toString()).sorted().toList())
                    .isEqualTo(List.of("Counter.cfg", "Counter.tla"));
        }
    }

    @Test
    void resolvesTheVerifiersFromConfiguredMirrors() throws IOException, NoSuchAlgorithmException {
        useUpstreamRepositories();
        @Language("kotlin")
        String stageJars = """

            tasks.register<Copy>("stageAlloy") {
                from(configurations.named("alloyTool"))
                into(layout.projectDirectory.dir("jar-mirror/org/alloytools/org.alloytools.alloy.dist/6.2.0"))
            }
            tasks.register<Copy>("stageTlc") {
                from(configurations.named("tlaplusTool")) {
                    rename { "tla2tools-1.7.4.jar" }
                }
                into(layout.projectDirectory.dir("jar-mirror/org/lamport/tla2tools/1.7.4"))
            }
            val localTlc = configurations.create("localTlc")
            dependencies.add(localTlc.name, "org.lamport:tla2tools:1.8.0@jar")
            tasks.register<Copy>("stageLocalTlc") {
                from(localTlc) {
                    rename { "tla2tools.jar" }
                }
                into(layout.projectDirectory.dir("tools"))
            }
            """;
        Files.writeString(project.resolve("build.gradle.kts"), stageJars, StandardOpenOption.APPEND);
        runner("stageAlloy", "stageTlc", "stageLocalTlc").build();

        @Language("kotlin")
        String mirrorSettings = """
            rootProject.name = "verification-consumer"
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    maven {
                        url = uri("jar-mirror")
                        metadataSources { artifact() }
                    }
                    ivy {
                        url = uri(providers.gradleProperty("formal.allium.downloadBaseUrl")
                            .orElse(uri("allium-mirror").toString()).get())
                        isAllowInsecureProtocol = url.scheme == "http"
                        patternLayout { artifact("v[revision]/[artifact]-[classifier].[ext]") }
                        metadataSources { artifact() }
                        content { includeModule("org.juxt", "allium") }
                    }
                }
            }
            """;
        Files.writeString(project.resolve("settings.gradle.kts"), mirrorSettings);

        Path mirror = Files.createDirectories(project.resolve("allium-mirror"));
        AlliumDistribution distribution = AlliumDistribution.forHost();
        var upstream = distribution
                .downloadUri(AlliumDistribution.DEFAULT_DOWNLOAD_BASE_URL, AlliumDistribution.VERSION)
                .toURL()
                .openConnection();
        upstream.setConnectTimeout(15_000);
        upstream.setReadTimeout(60_000);
        Path releaseDirectory = Files.createDirectory(mirror.resolve("v" + AlliumDistribution.VERSION));
        Path archive = releaseDirectory.resolve(distribution.fileName());
        try (var input = upstream.getInputStream()) {
            Files.copy(input, archive);
        }
        appendExample("allium-mirror.gradle.kts", "build.gradle.kts");
        writePassingSpecifications();

        BuildResult missing = runner("alliumCheck", "--offline").buildAndFail();
        assertOutputContains(missing, "Could not read the mirror's SHA-256 checksum");

        Path checksumFile = releaseDirectory.resolve(distribution.fileName() + ".sha256");
        Files.writeString(checksumFile, "0".repeat(64));
        BuildResult mismatched = runner("alliumCheck", "--offline").buildAndFail();
        assertOutputContains(mismatched, "SHA-256 mismatch");

        byte[] checksum = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive));
        String hex = HexFormat.of().formatHex(checksum);
        Files.writeString(checksumFile, hex + "  " + distribution.fileName() + "\n");
        BuildResult result = runner("check", "--offline").build();

        assertVerificationSucceeded(result);
        assertOutputContains(
                result,
                distribution
                        .downloadUri(mirror.toUri().toString(), AlliumDistribution.VERSION)
                        .toString());
        assertThat(project.resolve("build/tools/tlaplus")).doesNotExist();
        assertThat(project.resolve("build/tools/alloy")).doesNotExist();

        Files.delete(alliumLauncher());
        assertUsesProxyChecksumHeader(archive, hex);

        Path alloyJar = project.resolve(
                "jar-mirror/org/alloytools/org.alloytools.alloy.dist/6.2.0/" + "org.alloytools.alloy.dist-6.2.0.jar");
        Path mirroredVersion = Files.createDirectories(alloyJar.getParent().resolveSibling("6.2.0-mirror.1"));
        Files.copy(alloyJar, mirroredVersion.resolve("org.alloytools.alloy.dist-6.2.0-mirror.1.jar"));
        Files.delete(alloyJar);
        @Language("kotlin")
        String customAlloyVersion = """

            dependencies {
                add("alloyTool", "org.alloytools:org.alloytools.alloy.dist:6.2.0-mirror.1@jar")
            }
            """;
        Files.writeString(project.resolve("build.gradle.kts"), customAlloyVersion, StandardOpenOption.APPEND);
        assertOutcome(runner("alloyCheck", "--offline").build(), ":alloyCheck", SUCCESS);

        Files.copy(
                mirroredVersion.resolve("org.alloytools.alloy.dist-6.2.0-mirror.1.jar"),
                project.resolve("tools/org.alloytools.alloy.dist.jar"));
        @Language("kotlin")
        String settingsWithoutRepositories = """
            rootProject.name = "verification-consumer"
            """;
        Files.writeString(project.resolve("settings.gradle.kts"), settingsWithoutRepositories);
        appendExample("tlaplus-local.gradle.kts", "build.gradle.kts");
        appendExample("alloy-local.gradle.kts", "build.gradle.kts");
        fixture("Failing.als", "src/main/alloy/lib/Helper.als");
        assertThat(project.resolve("tools/tla2tools.jar")).isRegularFile();

        BuildResult local = runner("tlc", "alloyCheck", "--offline").build();
        assertOutcome(local, ":tlc", SUCCESS);
        assertOutcome(local, ":alloyCheck", SUCCESS);
        assertReportContains("tlaplus/models/Counter.cfg", "No error has been found");
        assertThat(report("alloy/lib/Helper.als")).doesNotExist();
    }

    @Test
    void requiresAPreviousDownloadForAnOfflineBuild() throws IOException {
        useUpstreamRepositories();
        fixture("Valid.allium", "src/main/allium/Model.allium");

        Path emptyCache = Files.createTempDirectory(Files.createDirectories(TEST_KIT_HOME), "empty-gradle-cache-");
        BuildResult result = runner("alliumCheck", "--offline")
                .withTestKitDir(emptyCache.toFile())
                .buildAndFail();

        assertOutputContains(result, "org.juxt:allium", "offline mode");
        assertThat(project.resolve("build/tools")).doesNotExist();
    }

    @Test
    void honorsSourceOverridesAndRemovesReportsForDeletedSpecifications() throws IOException {
        useUpstreamRepositories();
        appendExample("source-overrides.gradle.kts", "build.gradle.kts");
        fixture("UnusedEntity.allium", "src/main/allium/Default.allium");
        fixture("UnusedEntity.allium", "specs/allium/Outside.allium");
        fixture("UnusedEntity.allium", "specs/allium/core/draft-Ignored.allium");
        fixture("UnusedEntity.allium", "specs/allium/core/Notes.txt");
        fixture("Valid.allium", "specs/allium/core/Old.allium");
        fixture("Valid.allium", "specs/allium/core/Current.allium");

        assertOutcome(runner("alliumCheck").build(), ":alliumCheck", SUCCESS);
        assertReportContains("allium/core/Old.allium", "\"diagnostics\": []");

        Path launcher = alliumLauncher();
        Path localTools = Files.createDirectories(project.resolve("tools/allium"));
        Files.move(launcher, localTools.resolve(launcher.getFileName()));
        appendExample("allium-analyse.gradle.kts", "build.gradle.kts");
        Files.delete(project.resolve("specs/allium/core/Old.allium"));
        assertOutcome(runner("alliumCheck", "--offline").build(), ":alliumCheck", SUCCESS);

        assertReportContains("allium/core/Current.allium", "\"command\": \"analyse\"", "\"diagnostics\": []");
        try (var reports = Files.walk(report("allium"))) {
            assertThat(reports.filter(Files::isRegularFile).toList())
                    .isEqualTo(List.of(report("allium/core/Current.allium/verification.log")));
        }
    }

    @Test
    void reportsMissingTlaPlusModuleWithoutDownloadingTheVerifier() throws IOException {
        fixture("Passing.cfg", "src/main/tlaplus/Orphan.cfg");

        BuildResult result = runner("tlc", "--offline").buildAndFail();

        assertOutcome(result, ":tlc", FAILED);
        assertThat(Files.readString(report("tlaplus/Orphan.cfg/verification.log")))
                .isEqualTo("Missing TLA+ module Orphan.tla" + System.lineSeparator());
        assertThat(project.resolve("build/tools")).doesNotExist();
    }

    @Test
    void followsTheCounterTutorialsAndDetectsModelAndImplementationFailures() throws Exception {
        Files.delete(project.resolve("build.gradle.kts"));
        appendExample("tutorial-tlaplus.gradle.kts", "build.gradle.kts");
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile).replace(" version \"VERSION\"", "");
        Files.writeString(buildFile, build);
        fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
        fixture("Passing.cfg", "src/main/tlaplus/Counter.cfg");

        assertOutcome(runner("tlc").build(), ":tlc", SUCCESS);
        assertReportContains("tlaplus/Counter.cfg", "No error has been found");
        fixture("Failing.cfg", "src/main/tlaplus/Counter.cfg");
        assertOutcome(runner("tlc").buildAndFail(), ":tlc", FAILED);
        assertReportContains("tlaplus/Counter.cfg", "Invariant AlwaysZero is violated", "n = 0", "n = 1");
        fixture("Passing.cfg", "src/main/tlaplus/Counter.cfg");
        assertOutcome(runner("check").build(), ":tlc", SUCCESS);

        enableTutorialJava();
        appendExample("tutorial-test-dependencies.gradle.kts", "build.gradle.kts");
        useCheckoutSupportLibrary();
        fixture("BinaryCounter.java", "src/main/java/sample/BinaryCounter.java");
        fixture("CounterConformanceTest.java", "src/test/java/sample/CounterConformanceTest.java");
        Files.writeString(
                project.resolve("src/main/tlaplus/Counter.tla"),
                "\n" + fixtureText("TutorialCounterBindings.tla"),
                StandardOpenOption.APPEND);

        var passing = runner("test").build();
        assertOutcome(passing, ":tlc", SUCCESS);
        assertOutcome(passing, ":generateTlcBindings", SUCCESS);
        assertOutcome(passing, ":test", SUCCESS);
        assertThat(project.resolve("build/formal/tlaplus/Counter.states.dump")).isRegularFile();

        var implementation = project.resolve("src/main/java/sample/BinaryCounter.java");
        Files.writeString(implementation, Files.readString(implementation).replace("return 0;", "return 1;"));
        assertOutcome(runner("test").buildAndFail(), ":test", FAILED);
        fixture("BinaryCounter.java", "src/main/java/sample/BinaryCounter.java");
        assertOutcome(runner("test").build(), ":test", SUCCESS);
    }

    @ParameterizedTest
    @CsvSource({"allium,Allium,allium", "alloy,Alloy,als"})
    void followsTheTableConformanceTutorialsAndDetectsImplementationFailures(
            String language, String taskSuffix, String extension) throws Exception {
        var buildFile = project.resolve("build.gradle.kts");
        Files.delete(buildFile);
        appendExample("tutorial-" + language + ".gradle.kts", "build.gradle.kts");
        var build = Files.readString(buildFile).replace(" version \"VERSION\"", "");
        Files.writeString(buildFile, build);
        enableTutorialJava();
        appendExample("tutorial-test-dependencies.gradle.kts", "build.gradle.kts");
        useCheckoutSupportLibrary();
        var models = "src/main/" + language + "/";
        if (language.equals("alloy")) fixture("TutorialItems.als", models + "Items.als");
        fixture("Semantics." + extension, models + "Decision." + extension);
        var model = project.resolve(models + "Decision." + extension);
        Files.writeString(
                model, "\n" + fixtureText("Tutorial" + taskSuffix + "Exports." + extension), StandardOpenOption.APPEND);
        fixture("DecisionPolicy.java", "src/main/java/sample/DecisionPolicy.java");
        var withoutBindings = runner("test", "--configuration-cache").build();
        assertThat(withoutBindings.task(":" + language + "Check")).isNull();
        assertOutcome(withoutBindings, ":generate" + taskSuffix + "Bindings", NO_SOURCE);
        assertOutcome(withoutBindings, ":test", NO_SOURCE);

        fixture("DecisionConformanceTest.java", "src/test/java/sample/DecisionConformanceTest.java");
        Files.writeString(
                model,
                "\n" + fixtureText("Tutorial" + taskSuffix + "Bindings." + extension),
                StandardOpenOption.APPEND);

        var passing = runner("test", "--configuration-cache").build();
        assertOutcome(passing, ":generate" + taskSuffix + "Bindings", SUCCESS);
        assertOutcome(passing, ":" + language + "Check", SUCCESS);
        assertOutcome(passing, ":test", SUCCESS);
        var exported = project.resolve("build/formal/" + language + "/Decision.states.tsv");
        assertThat(StateTable.read(exported, List.of("x", "y", "mode", "allowed")))
                .hasSize(12);
        var cached = runner("test", "--configuration-cache").build();
        assertOutputContains(cached, "Reusing configuration cache.");

        var implementation = project.resolve("src/main/java/sample/DecisionPolicy.java");
        Files.writeString(implementation, Files.readString(implementation).replace("x && y", "x || y"));
        var failed = runner("test").buildAndFail();
        assertOutcome(failed, ":" + language + "Check", TaskOutcome.UP_TO_DATE);
        assertOutcome(failed, ":test", FAILED);
        assertThat(Files.readString(project.resolve("build/test-results/test/TEST-sample.DecisionConformanceTest.xml")))
                .contains("<failure", "DecisionState[");
        fixture("DecisionPolicy.java", "src/main/java/sample/DecisionPolicy.java");
        assertOutcome(runner("test").build(), ":test", SUCCESS);
    }

    @ParameterizedTest
    @CsvSource({"allium,alliumCheck,Semantics.allium,Decision.allium", "alloy,alloyCheck,TutorialItems.als,Items.als"})
    void followsTheAlliumAndAlloyTutorialsAndRecoversFromFailures(
            String language, String task, String modelFixture, String modelName) throws IOException {
        var buildFile = project.resolve("build.gradle.kts");
        Files.delete(buildFile);
        appendExample("tutorial-" + language + ".gradle.kts", "build.gradle.kts");
        Files.writeString(buildFile, Files.readString(buildFile).replace(" version \"VERSION\"", ""));
        var modelPath = "src/main/" + language + "/" + modelName;
        fixture(modelFixture, modelPath);

        assertOutcome(runner(task).build(), ":" + task, SUCCESS);
        if (language.equals("allium")) {
            assertReportContains(
                    "allium/Decision.allium",
                    "allium.rule.unreachableTrigger",
                    "\"severity\": \"info\"",
                    "\"findings\": []");
            fixture("UnusedEntity.allium", "src/main/allium/Unused.allium");
        } else {
            assertReportContains("alloy/Items.als", "2 command expectations passed");
            assertThat(Files.readString(report("alloy/Items.als/Items/001-HasItem.log")))
                    .contains("SAT=1; expected=1");
            assertThat(Files.readString(report("alloy/Items.als/Items/002-ExactlyOneItem.log")))
                    .contains("SAT=0; expected=0");
            var model = project.resolve(modelPath);
            Files.writeString(model, Files.readString(model).replace("#Item = 1", "no Item"));
        }

        assertOutcome(runner(task).buildAndFail(), ":" + task, FAILED);
        if (language.equals("allium")) {
            assertReportContains("allium/Unused.allium", "allium.entity.unused");
            Files.delete(project.resolve("src/main/allium/Unused.allium"));
        } else {
            assertReportContains("alloy/Items.als", "Unexpected Alloy results");
            assertThat(Files.readString(report("alloy/Items.als/Items/002-ExactlyOneItem.log")))
                    .contains("SAT=1; expected=0");
            assertThat(report("alloy/Items.als/Items/002-ExactlyOneItem.xml")).isRegularFile();
            fixture(modelFixture, modelPath);
        }
        assertOutcome(runner("check").build(), ":" + task, SUCCESS);
    }

    @Test
    void filtersTlcCasesWithAnExistingBinding() throws Exception {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/tlaplus/inventory"));
        writeTlaModel(models.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLES count, record, done
            Init == /\\ count \\in 1..2
                    /\\ record \\in 1..2
                    /\\ done = FALSE
            Next == done' = TRUE /\\ UNCHANGED <<count, record>>
            TypeOK == /\\ count \\in Nat
                      /\\ record \\in Nat
                      /\\ done \\in BOOLEAN
            Incomplete == ~done
            BindingTypeOK == count \\in Nat
            ====
            """);
        writeTlcConfig(models.resolve("Stock.cfg"), "INIT Init\nNEXT Next\nINVARIANT TypeOK\n");
        Files.writeString(models.resolve("Stock.bindings"), "package sample\ncount int\n");

        var scenarios = Files.createDirectories(models.resolve("Stock"));
        writeTlcConfig(
                scenarios.resolve("Incomplete.counterexample.cfg"), "INIT Init\nNEXT Next\nINVARIANT Incomplete\n");

        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile).replace("plugins {", "plugins {\n    java");
        var support = Class.forName("io.github.rahulsom.formal.support.TlcStates")
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        var jackson = Class.forName("com.fasterxml.jackson.core.JsonFactory")
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        Files.writeString(buildFile, build + /* language=kotlin */ """

            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies {
                testImplementation(files(uri("%s"), uri("%s")))
                testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
                testImplementation("org.assertj:assertj-core:3.27.7")
            }
            tlaplus { exportCounterexamples.set(true) }
            tasks.test { useJUnitPlatform() }
            """.formatted(support, jackson));

        appendExample("generated-bindings.gradle.kts", "build.gradle.kts");

        fixture("StockCasesTest.java", "src/test/java/StockCasesTest.java");
        var result = runner("test", "--configuration-cache").build();
        assertOutcome(result, ":tlc", SUCCESS);
        assertOutcome(result, ":generateTlcBindings", SUCCESS);
        assertOutcome(result, ":test", SUCCESS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROVED", "OMITTED", "MISSING", "FAILED", "NO_RESULT"})
    void checksLegacyProofsWithoutWritingIntoTheSourceTree(String outcome) throws IOException {
        var sources = Files.createDirectories(project.resolve("proof sources/nested"));
        Files.writeString(sources.resolve("Proof.tla"), outcome);
        Files.writeString(sources.resolve("Helper.tla"), "helper");
        if (outcome.equals("PROVED")) Files.writeString(sources.resolve("OtherProof.tla"), "PROVED");
        var external = Files.createDirectories(project.resolve("external"));
        Files.writeString(external.resolve("External.tla"), "external");
        fixture("LegacyTlapsProcess.java", "tools/LegacyTlapsProcess.java");
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

                tlaplus {
                    sourceDirectory.set(layout.projectDirectory.dir("proof sources"))
                    tlapsVersion.set("1.5.0")
                    tlapsIncludes.set(listOf("**/*Proof.tla"))
                    val executable = java.io.File(System.getProperty("java.home"), "bin/java").toPath()
                    val original = layout.projectDirectory.dir("proof sources/nested").asFile.toPath()
                    val java = if (original.root == executable.root) original.relativize(executable).toString() else executable.toString()
                    tlapsCommandLine.set(listOf(java, layout.projectDirectory.file("tools/LegacyTlapsProcess.java").asFile.absolutePath, "-I", "../../external", "-I", "+examples"))
                }
                """, StandardOpenOption.APPEND);
        var check = runner("tlaps", "--offline", "--configuration-cache");
        var result = outcome.equals("PROVED") ? check.build() : check.buildAndFail();
        assertOutcome(result, ":tlaps", outcome.equals("PROVED") ? SUCCESS : FAILED);
        assertThat(sources.resolve(".tlacache")).doesNotExist();
        assertThat(report("tlaps/sources/nested/.tlacache/Proof.tlaps")).isDirectory();
        if (outcome.equals("PROVED")) {
            assertReportContains("tlaps/modules/nested/Proof.tla", "All 1 obligation proved.");
            assertReportContains("tlaps/modules/nested/OtherProof.tla", "All 1 obligation proved.");
            try (var staged = Files.walk(report("tlaps"))) {
                assertThat(staged.filter(path -> path.getFileName().toString().equals("Helper.tla"))
                                .count())
                        .isEqualTo(1);
            }
            assertOutputContains(check.build(), "Reusing configuration cache");
        }
    }

    @Test
    void runsTlapsDirectlyAndOptsIntoCheckWithConfigurationCache() throws IOException {
        var models = Files.createDirectories(project.resolve("proof sources/nested"));
        var proof = writeTlaModel(models.resolve("Proof.tla"), "---- MODULE Proof ----\nTHEOREM TRUE OBVIOUS\n====\n");
        writeTlaModel(models.resolve("Helper.tla"), "---- MODULE Helper ----\n====\n");
        writeTlaModel(models.getParent().resolve("Outside.tla"), "---- MODULE Outside ----\n====\n");
        fixture("TlapsProcess.java", "tools/TlapsProcess.java");
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

            tlaplus {
                sourceDirectory.set(layout.projectDirectory.dir("proof sources"))
                tlapsEnabled.set(providers.gradleProperty("proofs").map { it.toBoolean() }.orElse(false))
                tlapsIncludes.set(listOf("nested/**"))
                tlapsExcludes.set(listOf("**/Helper.tla"))
                val java = java.io.File(System.getProperty("java.home"), "bin/java").absolutePath
                val fixture = layout.projectDirectory.file("tools/TlapsProcess.java").asFile.absolutePath
                tlapsCommandLine.set(listOf(java, fixture, "--threads", "2"))
            }
            """, StandardOpenOption.APPEND);

        var defaultCheck = runner("check", "--offline").build();
        assertOutcome(defaultCheck, ":tlc", NO_SOURCE);
        assertThat(defaultCheck.task(":tlaps")).isNull();
        var environment = new HashMap<>(System.getenv());
        environment.put(AlliumDistribution.GITHUB_TOKEN_ENV, "allium-fixture-token");
        environment.put("FORMAL_TLAPS_GITHUB_TOKEN", "tlaps-fixture-token");
        assertOutcome(runner("tlaps", "--offline").withEnvironment(environment).build(), ":tlaps", SUCCESS);
        assertReportContains("tlaps/nested/Proof.tla", "Proved Proof.tla");
        assertThat(report("tlaps/nested/Helper.tla")).doesNotExist();
        assertThat(report("tlaps/Outside.tla")).doesNotExist();

        var check = runner("check", "-Pproofs=true", "--offline", "--configuration-cache");
        assertOutcome(check.build(), ":tlaps", SUCCESS);
        Files.writeString(proof, "---- MODULE Proof ----\nTHEOREM FALSE OBVIOUS\n====\n");
        writeTlaModel(models.resolve("Works.tla"), "---- MODULE Works ----\nTHEOREM TRUE OBVIOUS\n====\n");
        var failed = check.buildAndFail();
        assertOutputContains(failed, "Reusing configuration cache.", "1 module(s) failed TLAPS proof checking");
        assertOutcome(failed, ":tlaps", FAILED);
        assertReportContains("tlaps/nested/Proof.tla", "Unproved obligation in Proof.tla");
        assertReportContains("tlaps/nested/Works.tla", "Proved Works.tla");

        Files.delete(proof);
        Files.delete(models.resolve("Works.tla"));
        check.build();
        assertThat(report("tlaps/nested/Works.tla/verification.log")).doesNotExist();
        assertOutcome(check.build(), ":tlaps", NO_SOURCE);
    }

    @Test
    void verifiesGroupedTlcScenariosExportsStatesAndRejectsMissingCounterexamples() throws IOException {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/tlaplus/warehouse.tla"));
        writeTlaModel(models.resolve("Stock.tla"), """
            ---- MODULE Stock ----
            EXTENDS Naturals
            VARIABLE count
            Init == count = 0
            Next == count' = 1
            Safe == count \\in 0..1
            Empty == count = 0
            InitiallyUnsafe == count > 0
            ====
            """);
        writeTlcConfig(models.resolve("Stock.cfg"), "INIT Init\nNEXT Next\nINVARIANT Safe\n");
        var scenarios = Files.createDirectories(models.resolve("Stock"));
        var counterexample = scenarios.resolve("Unlocked.counterexample.cfg");
        writeTlcConfig(counterexample, "INIT Init\nNEXT Next\nINVARIANT Empty\n");
        writeTlcConfig(
                scenarios.resolve("Initial.counterexample.cfg"), "INIT Init\nNEXT Next\nINVARIANT InitiallyUnsafe\n");
        appendExample("tlc-scenarios.gradle.kts", "build.gradle.kts");
        var first = runner("tlc", "--configuration-cache", "--info").build();
        assertOutcome(first, ":tlc", SUCCESS);
        assertOutputContains(
                first,
                "Checking TLC configuration " + Path.of("warehouse.tla", "Stock.cfg"),
                "Checking TLC configuration " + Path.of("warehouse.tla", "Stock", "Unlocked.counterexample.cfg"));
        assertThat(first.getOutput()).doesNotContain("TLC checked");
        assertThat(project.resolve("build/formal/tlaplus/warehouse.tla/Stock.states.dump"))
                .isRegularFile();
        var traces = project.resolve("build/formal/tlaplus/warehouse.tla/Stock");
        assertThat(TlcStates.read(traces.resolve("Unlocked.counterexample.dump"), List.of("count")))
                .extracting(state -> state.get("count"))
                .containsExactly("0", "1");
        assertThat(TlcStates.read(traces.resolve("Initial.counterexample.dump"), List.of("count")))
                .extracting(state -> state.get("count"))
                .containsExactly("0");
        for (var configuration : List.of(
                "warehouse.tla/Stock.cfg",
                "warehouse.tla/Stock/Unlocked.counterexample.cfg",
                "warehouse.tla/Stock/Initial.counterexample.cfg")) {
            var scratchModule = project.resolve("build/tmp/tlc/configurations")
                    .resolve(configuration)
                    .resolve("Naturals.tla");
            assertReportContains("tlaplus/" + configuration, "Parsing file " + scratchModule);
        }
        assertReportContains("tlaplus/warehouse.tla/Stock/Unlocked.counterexample.cfg", "Invariant Empty is violated");
        assertReportContains(
                "tlaplus/warehouse.tla/Stock/Initial.counterexample.cfg",
                "Invariant InitiallyUnsafe is violated by the initial state:");
        var cached = runner("tlc", "--configuration-cache").build();
        assertOutcome(cached, ":tlc", TaskOutcome.UP_TO_DATE);
        assertOutputContains(cached, "Reusing configuration cache.");
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile);
        Files.writeString(buildFile, build.replace("exportStates.set(true)", "exportStates.set(false)"));
        assertOutcome(runner("tlc", "--offline").build(), ":tlc", SUCCESS);
        assertThat(project.resolve("build/formal/tlaplus/warehouse.tla/Stock.states.dump"))
                .doesNotExist();
        assertThat(traces.resolve("Unlocked.counterexample.dump")).isRegularFile();
        Files.writeString(buildFile, build);
        Files.writeString(buildFile, /* language=kotlin */ """

            tlaplus { toolSha256.set("incorrect-digest") }
            """, StandardOpenOption.APPEND);
        assertOutputContains(runner("tlc", "--offline").buildAndFail(), "Verifier checksum mismatch");
        Files.writeString(buildFile, build + /* language=kotlin */ """
            tlaplus { arguments.addAll("-dfid", "1") }
            """);
        assertOutputContains(
                runner("tlc", "--offline").buildAndFail(),
                "TLC counterexample exports require full traces without -dfid");
        Files.writeString(buildFile, build);
        writeTlcConfig(counterexample, "INIT Init\nNEXT Next\nALIAS Projected\nINVARIANT Empty\n");
        assertOutputContains(
                runner("tlc", "--offline").buildAndFail(),
                "TLC counterexample exports require a configuration without ALIAS");
        assertThat(traces).doesNotExist();
        writeTlcConfig(counterexample, "INIT Init\nNEXT Next\nINVARIANT Safe\n");
        assertOutcome(runner("tlc", "--offline", "--configuration-cache").buildAndFail(), ":tlc", FAILED);
        assertThat(traces).doesNotExist();
    }

    @Test
    void runsAlloyExpectationsAndTypedExportsInAnIsolatedJvm() throws IOException {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/alloy/warehouse-é"));
        var model = models.resolve("Stock.als");
        writeAlloyModel(model, """
            abstract sig Availability {}
            one sig InStock, SoldOut extends Availability {}
            pred available[x: Availability] { x = InStock }
            fun artifacts[x: Availability]: set String { x = InStock => "shelf.csv" else "empty.csv" }
            pred Export { all x: Availability | some artifacts[x] }
            run Export for 2 expect 1
            """);
        fixture("AlloyStock.export", "src/main/alloy/warehouse-é/Stock.export");
        appendExample("alloy-exports.gradle.kts", "build.gradle.kts");
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

                    alloy { jvmArguments.addAll("-Dfile.encoding=US-ASCII", "-Dsun.stdout.encoding=US-ASCII") }
                    """, StandardOpenOption.APPEND);
        var result = runner("alloyCheck", "--configuration-cache").build();
        assertOutcome(result, ":alloyCheck", SUCCESS);
        assertThat(result.getOutput()).contains(models.resolve("Stock.export") + " is deprecated");
        assertThat(result.getOutput()).containsOnlyOnce("Stock.export is deprecated");
        assertThat(report("alloy/warehouse-é/Stock.als/verification.log"))
                .content()
                .containsOnlyOnce("Stock.export is deprecated");
        var table = Files.readString(project.resolve("build/formal/alloy/warehouse-é/Stock.states.tsv"));
        assertThat(table).as(table).contains("ready\tTRUE\t[\"shelf.csv\"]");
        assertThat(table).as(table).contains("empty\tFALSE\t[\"empty.csv\"]");
        var cached = runner("alloyCheck", "--configuration-cache").build();
        assertOutputContains(cached, "Reusing configuration cache.");
        var legacy = models.resolve("Stock.export");
        var plan = Files.readString(legacy);
        Files.delete(legacy);
        inline(model, "export", plan + "\nconstant literal old\nreplace literal old json:\"\\\"\\\"\"\n");
        assertOutcome(runner("alloyCheck", "--configuration-cache").build(), ":alloyCheck", SUCCESS);
        assertThat(StateTable.read(
                        project.resolve("build/formal/alloy/warehouse-é/Stock.states.tsv"), List.of("literal")))
                .hasSize(2)
                .allSatisfy(row -> assertThat(row.get("literal")).isEqualTo("\"\""));
        writeAlloyModel(model, "sig Item {} run { some Item } for 1 expect 0");
        assertOutcome(runner("alloyCheck", "--offline").buildAndFail(), ":alloyCheck", FAILED);
    }

    @Test
    void reportsAlloyMigrationWarningsOnceWhenVerificationFails() throws IOException {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/alloy"));
        writeAlloyModel(models.resolve("Stock.als"), "sig Item {} run { some Item } for 1 expect 0\n");
        Files.writeString(models.resolve("Stock.export"), "constant value old\n");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\nalloy { repository(); exportStates.set(true) }\n",
                StandardOpenOption.APPEND);
        var result = runner("alloyCheck", "--configuration-cache").buildAndFail();
        assertThat(result.getOutput()).containsOnlyOnce("Stock.export is deprecated");
        assertThat(report("alloy/Stock.als/verification.log")).content().containsOnlyOnce("Stock.export is deprecated");
    }

    @ParameterizedTest
    @CsvSource({
        "allium,alliumCheck,allium", "allium,alliumAnalyse,allium", "allium,alliumPlan,allium",
        "allium,alliumParse,allium", "tlaplus,tlc,cfg", "alloy,alloyCheck,als"
    })
    void selectsDistributionsFromEachTasksEffectiveLauncher(String language, String task, String extension)
            throws IOException {
        fixture(
                switch (language) {
                    case "tlaplus" -> "Passing.cfg";
                    case "alloy" -> "Passing.als";
                    default -> "Valid.allium";
                },
                "src/main/" + language + "/Counter." + extension);
        if (language.equals("tlaplus")) fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(
                buildFile,
                "import com.github.rahulsom.formal.VerificationTask\n"
                        + Files.readString(buildFile) + /* language=kotlin */ """

            tasks.named<VerificationTask>("%s") {
                commandLine.set(listOf("java", "-version"))
            }
            """.formatted(task));
        assertOutcome(runner(task, "--offline", "--configuration-cache").build(), ":" + task, SUCCESS);
        var cachedCustom = runner(task, "--offline", "--configuration-cache").build();
        assertOutcome(cachedCustom, ":" + task, SUCCESS);
        assertOutputContains(cachedCustom, "Reusing configuration cache.");

        useUpstreamRepositories();
        Files.writeString(buildFile, /* language=kotlin */ """

            %s { commandLine.set(listOf("must-not-run")) }
            tasks.named<VerificationTask>("%s") { commandLine.set(emptyList()) }
            """.formatted(language, task), StandardOpenOption.APPEND);
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        var cachedBuiltin = runner(task, "--configuration-cache").build();
        assertOutcome(cachedBuiltin, ":" + task, TaskOutcome.UP_TO_DATE);
        assertOutputContains(cachedBuiltin, "Reusing configuration cache.");
    }

    @ParameterizedTest
    @CsvSource({"allium,alliumCheck,Stock", "tlaplus,tlc,Counter", "alloy,alloyCheck,Stock"})
    void selectsAutomaticExportsFromThePrimaryTasksEffectiveLauncher(String language, String task, String model)
            throws IOException {
        writeLifecycleModel(language, true);
        Files.writeString(project.resolve("src/main/" + language + "/" + model + ".bindings"), "value string\n");
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(
                buildFile,
                "import com.github.rahulsom.formal.VerificationTask\n"
                        + Files.readString(buildFile) + /* language=kotlin */ """

            apply(plugin = "java")
            tasks.named<VerificationTask>("%s") {
                val expectedExports = providers.gradleProperty("expectedExports").map(String::toBoolean).orElse(false)
                val actualExports = exportStates
                commandLine.set(listOf("java", "-version"))
                doFirst { check(actualExports.get() == expectedExports.get()) }
            }
            """.formatted(task));
        for (var attempt = 0; attempt < 2; attempt++) {
            var custom = runner(task, "--offline", "--configuration-cache").build();
            assertOutcome(custom, ":" + task, SUCCESS);
            if (attempt > 0) assertOutputContains(custom, "Reusing configuration cache.");
            assertThat(hasFiles(project.resolve("build/formal/" + language))).isFalse();
        }

        useUpstreamRepositories();
        Files.writeString(buildFile, /* language=kotlin */ """

            %s { commandLine.set(listOf("must-not-run")) }
            tasks.named<VerificationTask>("%s") { commandLine.set(emptyList()) }
            """.formatted(language, task), StandardOpenOption.APPEND);
        for (var attempt = 0; attempt < 2; attempt++) {
            var builtin = runner(task, "--configuration-cache", "-PexpectedExports=true")
                    .build();
            assertOutcome(builtin, ":" + task, attempt == 0 ? SUCCESS : TaskOutcome.UP_TO_DATE);
            if (attempt > 0) assertOutputContains(builtin, "Reusing configuration cache.");
            assertThat(hasFiles(project.resolve("build/formal/" + language))).isTrue();
        }
    }

    @ParameterizedTest
    @CsvSource({"Analyse,analyse", "Plan,plan", "Parse,parse"})
    void runsIndependentAlliumCommandsWithoutEvaluatingExportPlans(String suffix, String command) throws IOException {
        useUpstreamRepositories();
        fixture("Valid.allium", "src/main/allium/warehouse/Stock.allium");
        Files.writeString(project.resolve("src/main/allium/warehouse/Stock.export"), "invalid export plan");
        Files.writeString(
                project.resolve("src/main/allium/warehouse/Stock.allium"),
                "\n-- @formal.mutation\n",
                StandardOpenOption.APPEND);
        var previousReport = report("allium/warehouse/Stock.allium/verification.log");
        Files.createDirectories(previousReport.getParent());
        Files.writeString(previousReport, "previous check");
        var previousExport = project.resolve("build/formal/allium/Stock.states.tsv");
        Files.createDirectories(previousExport.getParent());
        Files.writeString(previousExport, "previous export");

        var task = "allium" + suffix;
        var result = runner(task, "--configuration-cache").build();
        assertOutcome(result, ":" + task, SUCCESS);
        assertThat(result.task(":alliumCheck")).isNull();
        assertThat(report(task + "/warehouse/Stock.allium/" + command + ".json"))
                .isRegularFile();
        for (var other : List.of("analyse", "plan", "parse")) {
            if (!other.equals(command)) {
                assertThat(report(task + "/warehouse/Stock.allium/" + other + ".json"))
                        .doesNotExist();
            }
        }
        assertThat(Files.readString(previousReport)).isEqualTo("previous check");
        assertThat(Files.readString(previousExport)).isEqualTo("previous export");
        var cached = runner(task, "--configuration-cache").build();
        assertOutcome(cached, ":" + task, TaskOutcome.UP_TO_DATE);
        assertOutputContains(cached, "Reusing configuration cache.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"inline", "legacy", "mixed"})
    void requiresAnExportPlanForDeclaredAlliumMutationsButAllowsCliOnlyTasks(String representation) throws IOException {
        useUpstreamRepositories();
        fixture("Valid.allium", "src/main/allium/Stock.allium");
        var model = project.resolve("src/main/allium/Stock.allium");
        if (!representation.equals("legacy")) inline(model, "mutation", "guard Invariant\n");
        if (!representation.equals("inline")) {
            Files.writeString(model.resolveSibling("Stock.mutations"), "guard Invariant\n");
        }
        var result = runner("alliumCheck", "--configuration-cache").buildAndFail();
        assertOutputContains(
                result, representation.equals("mixed") ? "both inline and" : "requires @formal.export directives");
        assertOutcome(runner("alliumParse", "--configuration-cache").build(), ":alliumParse", SUCCESS);
    }

    @ParameterizedTest
    @CsvSource({"allium,allium,export", "allium,allium,mutations", "alloy,als,export"})
    void logsUnreadableMetadataAndContinuesWithLaterModels(String language, String extension, String metadata)
            throws IOException {
        useUpstreamRepositories();
        var source = Files.createDirectories(project.resolve("src/main/" + language));
        for (var name : List.of("A", "Z")) {
            if (language.equals("allium")) fixture("Valid.allium", "src/main/allium/" + name + ".allium");
            else Files.writeString(source.resolve(name + ".als"), "pred Export {}\nrun Export for 1 expect 1\n");
        }
        Files.write(source.resolve("A." + metadata), new byte[] {(byte) 0xc3, (byte) 0x28});
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\n" + language + " { exportStates.set(" + language.equals("alloy") + ") }\n",
                StandardOpenOption.APPEND);
        var result = runner(language + "Check").buildAndFail();
        assertOutputContains(result, "1 specification(s) failed.");
        assertThat(report(language + "/A." + extension + "/verification.log"))
                .content()
                .contains(
                        "Cannot read @formal.",
                        source.resolve("A." + extension).toString(),
                        source.resolve("A." + metadata).toString());
        assertThat(report(language + "/Z." + extension + "/verification.log")).isRegularFile();
    }

    @ParameterizedTest
    @CsvSource({"allium,allium", "alloy,als"})
    void clearsAutomaticExportsAndContinuesAfterUnreadableModelText(String language, String extension)
            throws IOException {
        useUpstreamRepositories();
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

                    apply(plugin = "java")
                    """, StandardOpenOption.APPEND);
        var source = Files.createDirectories(project.resolve("src/main/" + language));
        for (var name : List.of("A", "Z")) {
            var model = source.resolve(name + "." + extension);
            if (language.equals("allium")) {
                fixture("Snapshot.allium", "src/main/allium/" + name + ".allium");
                inline(model, "export", fixtureText("AlliumStock.export"));
                inline(model, "binding", "accepted boolean\n");
            } else {
                Files.writeString(model, "pred Export {}\nrun Export for 1 expect 1\n");
                inline(model, "export", "constant count value\n");
                inline(model, "binding", "count string\n");
            }
        }
        var check = runner(language + "Check", "--configuration-cache");
        assertOutcome(check.build(), ":" + language + "Check", SUCCESS);
        var exports = project.resolve("build/formal/" + language);
        assertThat(exports.resolve("A.states.tsv")).isRegularFile();
        Files.write(source.resolve("A." + extension), new byte[] {(byte) 0xc3, (byte) 0x28});
        assertOutputContains(check.buildAndFail(), "1 specification(s) failed.");
        assertThat(report(language + "/A." + extension + "/verification.log"))
                .content()
                .contains("Cannot read @formal.");
        assertThat(report(language + "/Z." + extension + "/verification.log")).isRegularFile();
        assertThat(exports).doesNotExist();
    }

    @Test
    void acceptsAnEmptyLegacyMutationFileWithoutAnExportPlan() throws IOException {
        useUpstreamRepositories();
        fixture("Valid.allium", "src/main/allium/Stock.allium");
        Files.writeString(project.resolve("src/main/allium/Stock.mutations"), "  \n# no mutations\n");
        var result = runner("alliumCheck", "--configuration-cache").build();
        assertOutcome(result, ":alliumCheck", SUCCESS);
        assertOutputContains(result, "Stock.mutations is deprecated", "-- @formal.mutation");
    }

    @Test
    void clearsAutomaticExportsBeforeRejectingConflictingDeclarations() throws IOException {
        useUpstreamRepositories();
        fixture("Snapshot.allium", "src/main/allium/Stock.allium");
        var model = project.resolve("src/main/allium/Stock.allium");
        inline(model, "export", fixtureText("AlliumStock.export"));
        inline(model, "binding", "accepted boolean\n");
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

                    apply(plugin = "java")
                    """, StandardOpenOption.APPEND);
        var check = runner("alliumCheck", "--configuration-cache");
        assertOutcome(check.build(), ":alliumCheck", SUCCESS);
        var exported = project.resolve("build/formal/allium/Stock.states.tsv");
        assertThat(exported).isRegularFile();
        Files.writeString(model.resolveSibling("Stock.export"), fixtureText("AlliumStock.export"));
        assertOutputContains(check.buildAndFail(), "both inline and");
        assertThat(exported).doesNotExist();
    }

    @Test
    void rejectsMalformedAutomaticAlloyExportsButHonorsExplicitOptOut() throws IOException {
        useUpstreamRepositories();
        var model = project.resolve("src/main/alloy/Stock.als");
        Files.createDirectories(model.getParent());
        Files.writeString(model, "pred Export {}\nrun Export for 1 expect 1\n");
        inline(model, "binding", "count string\n");
        inline(model, "export", "constant count value\n");
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(buildFile, /* language=kotlin */ """

            apply(plugin = "java")
            """, StandardOpenOption.APPEND);
        var check = runner("alloyCheck", "--configuration-cache");
        assertOutcome(check.build(), ":alloyCheck", SUCCESS);
        var exported = project.resolve("build/formal/alloy/Stock.states.tsv");
        assertThat(exported).isRegularFile();
        Files.writeString(
                model, Files.readString(model).replace("@formal.export constant count value", "@formal.export"));
        assertOutputContains(check.buildAndFail(), "Expected @formal.binding, @formal.export, or @formal.mutation");
        assertThat(exported).doesNotExist();
        Files.writeString(buildFile, "\nalloy { exportStates.set(false) }\n", StandardOpenOption.APPEND);
        assertOutcome(check.build(), ":alloyCheck", SUCCESS);
        assertThat(exported).doesNotExist();
    }

    @Test
    void runsAlliumAnalysisAndExportsItsParsedAst() throws IOException {
        useUpstreamRepositories();
        fixture("Valid.allium", "src/main/allium/warehouse/Stock.allium");
        appendExample("allium-diagnostics.gradle.kts", "build.gradle.kts");
        assertOutcome(runner("alliumCheck", "--configuration-cache").build(), ":alliumCheck", SUCCESS);
        for (var command : List.of("analyse", "plan", "parse")) {
            assertThat(report("allium/warehouse/Stock.allium/" + command + ".json"))
                    .isRegularFile();
        }
        assertThat(Files.readString(report("allium/warehouse/Stock.allium/parse.json")))
                .contains("\"module\"");
        var cached = runner("alliumCheck", "--configuration-cache").build();
        assertOutcome(cached, ":alliumCheck", TaskOutcome.UP_TO_DATE);
        assertOutputContains(cached, "Reusing configuration cache.");
    }

    @Test
    void verifiesFiniteAlliumSnapshotsAndMutationsWithoutConsumerJavaCode() throws IOException {
        useUpstreamRepositories();
        fixture("Snapshot.allium", "src/main/allium/warehouse/Stock.allium");
        var models = project.resolve("src/main/allium/warehouse");
        fixture("AlliumStock.export", "src/main/allium/warehouse/Stock.export");
        fixture("Stock.mutations", "src/main/allium/warehouse/Stock.mutations");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\nallium { exportStates.set(true) }\n",
                StandardOpenOption.APPEND);
        var result = runner("alliumCheck", "--configuration-cache").build();
        assertOutcome(result, ":alliumCheck", SUCCESS);
        assertOutputContains(
                result,
                "Stock.export is deprecated",
                "-- @formal.export",
                "Stock.mutations is deprecated",
                "-- @formal.mutation");
        var exported = project.resolve("build/formal/allium/warehouse/Stock.states.tsv");
        assertThat(Files.readAllLines(exported)).isEqualTo(List.of("blocked\taccepted", "FALSE\tTRUE", "TRUE\tFALSE"));
        assertThat(Files.readString(
                        report("allium/warehouse/Stock.allium/Stock-without-require_veto.allium.counterexample.tsv")))
                .contains("TRUE\tTRUE");
        assertThat(report("allium/warehouse/Stock.allium/parse.json")).exists();
        var cached = runner("alliumCheck", "--configuration-cache", "--offline").build();
        assertOutcome(cached, ":alliumCheck", SUCCESS);
        // Offline mode changes the task graph cache key, so reuse that entry on the following run.
        assertOutputContains(
                runner("alliumCheck", "--configuration-cache", "--offline").build(), "Reusing configuration cache.");
        Files.writeString(models.resolve("Stock.mutations"), "require_veto MissingInvariant\n");
        var invalid = runner("alliumCheck", "--offline").buildAndFail();
        assertOutputContains(
                invalid, models.resolve("Stock.mutations") + ":1: Unknown expected invariant: MissingInvariant");
        Files.delete(models.resolve("Stock.export"));
        var missing = runner("alliumCheck", "--offline").buildAndFail();
        assertOutputContains(missing, "requires @formal.export directives");
    }

    @Test
    void evaluatesInlineAlliumExportsAndMutationsAndTracksEdits() throws IOException {
        useUpstreamRepositories();
        fixture("Snapshot.allium", "src/main/allium/warehouse/Stock.allium");
        var model = project.resolve("src/main/allium/warehouse/Stock.allium");
        inline(model, "export", fixtureText("AlliumStock.export"));
        inline(model, "mutation", "require_veto Veto\n");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\nallium { exportStates.set(true) }\n",
                StandardOpenOption.APPEND);
        var result = runner("alliumCheck", "--configuration-cache").build();
        assertOutcome(result, ":alliumCheck", SUCCESS);
        assertThat(result.getOutput()).doesNotContain("is deprecated; move its declarations");
        assertThat(project.resolve("build/formal/allium/warehouse/Stock.states.tsv"))
                .content()
                .contains("blocked\taccepted", "FALSE\tTRUE", "TRUE\tFALSE");
        assertThat(report("allium/warehouse/Stock.allium/Stock-without-require_veto.allium.counterexample.tsv"))
                .content()
                .contains("TRUE\tTRUE");
        assertOutputContains(runner("alliumCheck", "--configuration-cache").build(), "Reusing configuration cache.");
        Files.writeString(
                model,
                Files.readString(model)
                        .replace(
                                "@formal.mutation require_veto Veto",
                                "@formal.mutation require_veto Veto\n-- @formal.mutation require_veto MissingInvariant"));
        assertOutputContains(
                runner("alliumCheck", "--configuration-cache").buildAndFail(),
                model + ":" + Files.readAllLines(model).size() + ": Unknown expected invariant: MissingInvariant");
        assertThat(report("allium/warehouse/Stock.allium/Stock-without-require_veto.allium.counterexample.tsv"))
                .content()
                .contains("TRUE\tTRUE");
        assertThat(report("allium/warehouse/Stock.allium/Stock-without-require_veto-2.allium.parse.json"))
                .isRegularFile();
    }

    @ParameterizedTest
    @ValueSource(strings = {"alliumParse", "alliumPlan", "alliumAnalyse"})
    void verifiesSnapshotsForAdditionalAlliumTasks(String task) throws IOException {
        useUpstreamRepositories();
        fixture("Snapshot.allium", "src/main/allium/Stock.allium");
        var model = project.resolve("src/main/allium/Stock.allium");
        inline(model, "export", fixtureText("AlliumStock.export"));
        inline(model, "mutation", "require_veto Veto\n");
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(
                buildFile,
                "import com.github.rahulsom.formal.VerificationTask\n"
                        + Files.readString(buildFile) + /* language=kotlin */ """

                tasks.named<VerificationTask>("%s") { verifyAlliumSnapshots.set(true) }
                """.formatted(task));
        assertOutcome(runner(task, "--configuration-cache").build(), ":" + task, SUCCESS);
        var log = report(task + "/Stock.allium/verification.log");
        assertThat(log).content().contains("Finite snapshots checked: 2; named mutations verified.");
        Files.writeString(model, Files.readString(model).replace("require_veto Veto", "require_veto MissingInvariant"));
        assertOutputContains(
                runner(task, "--configuration-cache").buildAndFail(), "Unknown expected invariant: MissingInvariant");
        assertThat(log).content().contains("Unknown expected invariant: MissingInvariant");
    }

    private String fixtureText(String name) throws IOException {
        try (var input = resource("verifiers/" + name)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void inline(Path model, String kind, String declarations) throws IOException {
        var prefix =
                model.toString().endsWith(".tla") ? "\\*" : model.toString().endsWith(".als") ? "//" : "--";
        var comments = declarations
                .lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .map(line -> prefix + " @formal." + kind + " " + line + "\n")
                .collect(Collectors.joining());
        Files.writeString(model, "\n" + comments, StandardOpenOption.APPEND);
    }

    @Test
    void validatesAnInvalidBindingSidecarWhenTheSelectedTlcModuleIsMissing() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                    plugins { id("io.github.rahulsom.formal.tlaplus") }
                    """);
        var models = Files.createDirectories(project.resolve("src/main/tlaplus"));
        Files.writeString(models.resolve("Stock.cfg"), "INIT Init\nNEXT Next\n");
        var sidecar = Files.createDirectory(models.resolve("Stock.bindings"));
        var result = runner("generateTlcBindings", "--offline", "--configuration-cache")
                .buildAndFail();
        assertOutputContains(result, sidecar + ": Expected a regular file");
        assertThat(result.task(":tlc")).isNull();
    }

    @ParameterizedTest
    @CsvSource({
        "tlaplus,Tlc,tla,typo",
        "allium,Allium,allium,typo",
        "alloy,Alloy,als,typo",
        "lean,Lean,lean,typo",
        "lean,Lean,lean,missing",
        "lean,Lean,lean,blank"
    })
    void rejectsInvalidDirectivesWithoutEnablingBindings(
            String language, String suffix, String extension, String representation) throws IOException {
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "plugins { id(\"io.github.rahulsom.formal." + language + "\") }\n");
        var model = project.resolve("src/main/" + language + "/Stock." + extension);
        Files.createDirectories(model.getParent());
        var comment = extension.equals("tla") ? "\\*" : extension.equals("als") ? "//" : "--";
        var directive = switch (representation) {
            case "missing" -> "binding";
            case "blank" -> "binding   ";
            default -> "bindng count int";
        };
        Files.writeString(model, comment + " @formal." + directive + "\n");
        var result = runner("generate" + suffix + "Bindings", "--offline", "--configuration-cache")
                .buildAndFail();
        assertOutputContains(result, "Stock." + extension + ":1", "Expected @formal.binding");
        var verifier = language.equals("tlaplus") ? "tlc" : language + "Check";
        assertThat(result.task(":" + verifier)).isNull();
    }

    @ParameterizedTest
    @CsvSource({"allium,Allium,allium", "alloy,Alloy,als"})
    void ignoresDisabledExportsWithoutBindings(String language, String suffix, String extension) throws Exception {
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "plugins { java; id(\"io.github.rahulsom.formal." + language + "\") }\n" + language
                        + " { exportStates.set(false) }\n");
        useCheckoutSupportLibrary();
        var model = project.resolve("src/main/" + language + "/Stock." + extension);
        Files.createDirectories(model.getParent());
        Files.writeString(model, (language.equals("alloy") ? "//" : "--") + " @formal.export\n");
        var compile = runner("compileTestJava", "--offline", "--configuration-cache");
        assertOutcome(compile.build(), ":generate" + suffix + "Bindings", NO_SOURCE);
        assertOutputContains(compile.build(), "Reusing configuration cache.");
    }

    @ParameterizedTest
    @CsvSource({
        "allium,Allium,allium,false",
        "alloy,Alloy,als,false",
        "allium,Allium,allium,true",
        "alloy,Alloy,als,true"
    })
    void invalidatesBindingGenerationWhenAnEmptyExportDirectoryAppears(
            String language, String suffix, String extension, boolean excluded) throws IOException {
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "plugins { id(\"io.github.rahulsom.formal." + language + "\") }\n");
        var model = project.resolve("src/main/" + language + "/Stock." + extension);
        Files.createDirectories(model.getParent());
        if (language.equals("allium")) {
            fixture("Snapshot.allium", "src/main/allium/Stock.allium");
            inline(model, "export", fixtureText("AlliumStock.export"));
            inline(model, "binding", "package sample\naccepted boolean\n");
        } else {
            Files.writeString(model, "pred Export {}\nrun Export for 1 expect 1\n");
            inline(model, "export", "constant count value\n");
            inline(model, "binding", "package sample\ncount string\n");
        }
        if (excluded) {
            Files.writeString(
                    model.resolveSibling("Stock.bindings"),
                    language.equals("allium")
                            ? "package sample\naccepted boolean\n"
                            : "package sample\ncount string\n");
            Files.writeString(
                    model,
                    Files.readString(model)
                            .lines()
                            .filter(line -> !line.contains("@formal.binding"))
                            .collect(Collectors.joining("\n", "", "\n")));
            Files.writeString(
                    project.resolve("build.gradle.kts"),
                    "\n" + language + " { excludes.add(\"**/Stock.*\") }\n",
                    StandardOpenOption.APPEND);
        }
        var task = "generate" + suffix + "Bindings";
        var generate = runner(task, "--offline", "--configuration-cache");
        assertOutcome(generate.build(), ":" + task, SUCCESS);
        var invalid = Files.createDirectory(model.resolveSibling("Stock.export"));
        assertOutputContains(generate.buildAndFail(), "Expected a regular file", invalid.toString());
        Files.delete(invalid);
        assertOutcome(generate.build(), ":" + task, UP_TO_DATE);
    }

    @ParameterizedTest
    @CsvSource({
        "Counter,tla,false",
        "Counter,TLA,false",
        "counter,tla,false",
        "counter,TLA,false",
        "Counter,tla,true",
        "Counter,TLA,true",
        "counter,tla,true",
        "counter,TLA,true"
    })
    void runsTlcAndReadsGeneratedBindingsWhenConfigurationCasingDiffers(
            String modelName, String suffix, boolean multilineHeader) throws Exception {
        useUpstreamRepositories();
        fixture("Counter.tla", "src/main/tlaplus/" + modelName + "." + suffix);
        var model = project.resolve("src/main/tlaplus/" + modelName + "." + suffix);
        if (multilineHeader)
            Files.writeString(model, Files.readString(model).replace("MODULE Counter", "MODULE\nCounter"));
        var configuration = modelName.equals("Counter") ? "counter" : "Counter";
        assumeTrue(Files.exists(model.resolveSibling(configuration + ".tla")));
        fixture("Passing.cfg", "src/main/tlaplus/" + configuration + ".cfg");
        inline(model.resolveSibling(modelName + ".tla"), "binding", "package sample\nrecord CounterState\nn int\n");
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(buildFile, Files.readString(buildFile).replace("plugins {", "plugins {\n    java"));
        appendExample("tutorial-test-dependencies.gradle.kts", "build.gradle.kts");
        Files.writeString(buildFile, "\ntlaplus { repository() }\n", StandardOpenOption.APPEND);
        useCheckoutSupportLibrary();
        fixture("BinaryCounter.java", "src/main/java/sample/BinaryCounter.java");
        fixture("CounterConformanceTest.java", "src/test/java/sample/CounterConformanceTest.java");
        var result = runner("test", "--configuration-cache").build();
        assertOutcome(result, ":tlc", SUCCESS);
        assertOutcome(result, ":test", SUCCESS);
        assertThat(project.resolve("build/formal/tlaplus/" + configuration + ".states.dump"))
                .isRegularFile();
    }

    @Test
    void retainsTlcFilenameValidationForDistinctHardLinks() throws IOException {
        useUpstreamRepositories();
        fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
        var model = project.resolve("src/main/tlaplus/Counter.tla");
        Files.createLink(model.resolveSibling("Alias.tla"), model);
        fixture("Passing.cfg", "src/main/tlaplus/Alias.cfg");
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

                    tlaplus { repository(); includes.set(listOf("Alias.cfg")) }
                    """, StandardOpenOption.APPEND);
        var result = runner("tlc", "--configuration-cache").buildAndFail();
        assertOutcome(result, ":tlc", FAILED);
        assertOutputContains(result, "File name 'Alias' does not match", "Counter");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "(* comment *)", "(* outer (* nested *) *)\n", "\\* comment\n"})
    void runsTlcWithLexerTriviaAfterTheOpeningToken(String separator) throws IOException {
        useUpstreamRepositories();
        fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
        var model = project.resolve("src/main/tlaplus/Counter.tla");
        Files.writeString(model, Files.readString(model).replace("MODULE Counter", "MODULE" + separator + "Counter"));
        fixture("Passing.cfg", "src/main/tlaplus/Counter.cfg");
        assertOutcome(runner("tlc", "--configuration-cache").build(), ":tlc", SUCCESS);
    }

    @Test
    void discoversInlineTlcBindingsWithoutAConfigurationAndRemovesDeletedDeclarations() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
            plugins {
                java
                id("io.github.rahulsom.formal.tlaplus")
            }
            """);
        fixture("Counter.tla", "src/main/tlaplus/Counter.tla");
        var model = project.resolve("src/main/tlaplus/Counter.tla");
        var original = Files.readString(model);
        var generate = runner("generateTlcBindings", "--offline", "--configuration-cache");
        assertOutcome(generate.build(), ":generateTlcBindings", NO_SOURCE);
        inline(model, "binding", "package sample\nn int\n");
        var first = generate.build();
        assertOutcome(first, ":generateTlcBindings", SUCCESS);
        assertThat(first.task(":tlc")).isNull();
        var generated = project.resolve("build/generated/sources/tlc/test/java/sample/CounterState.java");
        assertThat(generated).content().contains("record CounterState(int n)");
        assertThat(generated).content().contains("stream(Path ").doesNotContain("stream()");
        var cases = generated.resolveSibling("CounterCases.java");
        assertThat(cases).doesNotExist();
        var cached = generate.build();
        assertOutputContains(cached, "Reusing configuration cache.");
        assertOutcome(cached, ":generateTlcBindings", TaskOutcome.UP_TO_DATE);
        Files.writeString(model, Files.readString(model).replace("@formal.binding n int", "@formal.binding n string"));
        assertOutcome(generate.build(), ":generateTlcBindings", SUCCESS);
        assertThat(generated)
                .content()
                .containsAnyOf("record CounterState(java.lang.String n)", "record CounterState(String n)");
        fixture("Passing.cfg", "src/main/tlaplus/Counter/Regression.cfg");
        assertOutcome(generate.build(), ":generateTlcBindings", UP_TO_DATE);
        assertThat(generated).content().doesNotContain("stream()");
        assertThat(cases).doesNotExist();
        fixture("Passing.cfg", "src/main/tlaplus/Counter.cfg");
        assertOutcome(generate.build(), ":generateTlcBindings", SUCCESS);
        assertThat(generated).content().contains("stream()");
        assertThat(cases).isRegularFile();
        Files.writeString(model, original);
        assertThat(generate.build().task(":generateTlcBindings").getOutcome()).isIn(SUCCESS, NO_SOURCE);
        assertThat(generated).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tracksBindingsForGroupedTlcModelsOutsideTheSourceDirectory(boolean inline) throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
            plugins { id("io.github.rahulsom.formal.tlaplus") }
            tlaplus { sourceDirectory.set(layout.projectDirectory.dir("models/Counter")) }
            """);
        fixture("Counter.tla", "models/Counter.tla");
        fixture("Passing.cfg", "models/Counter/Regression.cfg");
        var model = project.resolve("models/Counter.tla");
        var schema = project.resolve("models/Counter.bindings");
        if (inline) inline(model, "binding", "package sample\nn int\n");
        else Files.writeString(schema, "package sample\nn int\n");
        var generate = runner("generateTlcBindings", "--offline", "--no-build-cache", "--configuration-cache");
        assertOutcome(generate.build(), ":generateTlcBindings", SUCCESS);
        var generated = project.resolve("build/generated/sources/tlc/test/java/sample/CounterState.java");
        assertThat(generated).content().contains("record CounterState(int n)");
        assertThat(generated)
                .content()
                .contains("counterexample(", "stream(Path ")
                .doesNotContain("stream()");
        assertThat(generated.resolveSibling("CounterCases.java")).doesNotExist();
        assertOutcome(generate.build(), ":generateTlcBindings", TaskOutcome.UP_TO_DATE);
        var declarations = inline ? model : schema;
        Files.writeString(declarations, Files.readString(declarations).replace("n int", "n string"));
        assertOutcome(generate.build(), ":generateTlcBindings", SUCCESS);
        assertThat(generated)
                .content()
                .containsAnyOf("record CounterState(java.lang.String n)", "record CounterState(String n)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidatesBindingCacheWhenSameNamedModelsExchangeDirectories(boolean external) throws IOException {
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """

            buildCache { local { directory = file(".gradle/verification-cache") } }
            """, StandardOpenOption.APPEND);
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
            plugins { id("io.github.rahulsom.formal.tlaplus") }
            """);
        var source = external ? "models/Counter" : "src/main/tlaplus";
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\ntlaplus { sourceDirectory.set(layout.projectDirectory.dir(\"" + source + "\")) }\n",
                StandardOpenOption.APPEND);
        var eastName = external ? source + "/Counter" : source + "/east/Counter";
        var westName = external ? "models/Counter" : source + "/west/Counter";
        var models = List.of(eastName, westName);
        for (var index = 0; index < models.size(); index++) {
            var name = models.get(index);
            fixture("Counter.tla", name + ".tla");
            fixture("Passing.cfg", external && index == 1 ? source + "/Regression.cfg" : name + ".cfg");
            inline(
                    project.resolve(name + ".tla"),
                    "binding",
                    "package sample." + (index == 0 ? "east" : "west") + "\nn int\n");
        }
        var generate = runner("generateTlcBindings", "--offline", "--build-cache", "--configuration-cache");
        assertOutcome(generate.build(), ":generateTlcBindings", SUCCESS);
        var generated = project.resolve("build/generated/sources/tlc/test/java/sample/east/CounterState.java");
        var original = Files.readString(generated);
        assertThat(original).contains(external ? "stream()" : "east/Counter");
        var east = project.resolve(eastName + ".tla");
        var west = project.resolve(westName + ".tla");
        var previous = Files.readString(east);
        Files.writeString(east, Files.readString(west));
        Files.writeString(west, previous);
        assertOutcome(generate.build(), ":generateTlcBindings", SUCCESS);
        assertThat(generated).content().isNotEqualTo(original);
        if (external) assertThat(generated).content().doesNotContain("stream()");
        else assertThat(generated).content().contains("west/Counter");
    }

    @Test
    void generatesBindingsIndependentlyOfTlcAndRemovesDeletedBindings() throws Exception {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
            plugins {
                java
                id("io.github.rahulsom.formal.tlaplus")
            }
            tlaplus {
                sourceDirectory.set(layout.projectDirectory.dir("specs"))
            }
            """);
        var models = Files.createDirectories(project.resolve("specs/inventory"));
        var schema = models.resolve("Stock.bindings");
        var generate = runner("generateTlcBindings", "--offline", "--configuration-cache");
        assertOutcome(generate.build(), ":generateTlcBindings", NO_SOURCE);
        fixture("Stock.bindings", "specs/inventory/Stock.bindings");
        var source = project.resolve("build/generated/sources/tlc/test/java/sample/StockState.java");
        var first = generate.build();
        assertOutcome(first, ":generateTlcBindings", SUCCESS);
        assertOutputContains(first, "Stock.bindings is deprecated", "\\* @formal.binding");
        assertThat(first.task(":tlc")).isNull();
        assertThat(source).content().contains("stream()");
        assertThat(source.resolveSibling("StockCases.java")).isRegularFile();
        var classes = Files.createDirectory(temporaryDirectory.resolve("compiled-bindings"));
        var support = Path.of(TlcStates.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "--release",
                                "17",
                                "-classpath",
                                support.toString(),
                                "-d",
                                classes.toString(),
                                source.toString()))
                .isZero();
        try (var loader = new URLClassLoader(
                new URL[] {classes.toUri().toURL()}, getClass().getClassLoader())) {
            var stock = loader.loadClass("sample.StockState");
            var action = loader.loadClass("sample.StockState$Action");
            var components = stock.getRecordComponents();
            assertThat(components).extracting(component -> component.getName()).containsExactly("count", "actions");
            assertThat(components[0].getType()).isEqualTo(int.class);
            assertThat(components[1].getGenericType()).isInstanceOfSatisfying(ParameterizedType.class, type -> {
                assertThat(type.getRawType()).isEqualTo(List.class);
                assertThat(type.getActualTypeArguments()).containsExactly(action);
            });
        }
        var javaSource = Files.readString(source);
        assertThat(javaSource.contains("\"inventory/Stock.tla\"")).isTrue();
        assertThat(javaSource.contains("case \"add\" -> ADD;")).isTrue();

        var second = generate.build();
        assertOutputContains(second, "Reusing configuration cache.");
        assertOutcome(second, ":generateTlcBindings", TaskOutcome.UP_TO_DATE);

        Files.delete(schema);
        assertThat(generate.build().task(":generateTlcBindings").getOutcome()).isIn(SUCCESS, NO_SOURCE);
        assertThat(Files.exists(source)).isFalse();
        assertThat(source.resolveSibling("StockCases.java")).doesNotExist();
        assertOutcome(generate.build(), ":generateTlcBindings", NO_SOURCE);
    }

    @ParameterizedTest
    @CsvSource({"allium, Allium, allium", "alloy, Alloy, als"})
    void generatesAndReplaysTableBindingsByDefault(String language, String taskSuffix, String extension)
            throws Exception {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/" + language + "/inventory"));
        var plan = models.resolve("Stock.export");
        var schema = models.resolve("Stock.bindings");
        var inputRow = """
            package sample
            accepted boolean
            contents string[]
            label enum Label FIRST=%s SECOND=%s
            """;
        if (language.equals("allium")) {
            fixture("Snapshot.allium", "src/main/allium/inventory/Stock.allium");
            Files.writeString(plan, """
                initial phase inputs
                initial passed false
                input blocked veto
                output accepted passed
                output contents files
                output label author
                uppercase label
                coverage passed
                """);
            Files.writeString(schema, inputRow.formatted("BOT", "HUMAN"));
        } else {
            writeAlloyModel(models.resolve("Stock." + extension), """
                abstract sig Availability {}
                one sig InStock, SoldOut extends Availability {}
                pred available[x: Availability] { x = InStock }
                fun artifacts[x: Availability]: set String { x = InStock => "build.gradle" else "src/App.java" }
                pred Export { all x: Availability | some artifacts[x] }
                run Export for 2 expect 1
                """);
            Files.writeString(plan, """
                input label Availability
                output accepted available
                strings contents artifacts label
                map label InStock=ready SoldOut=empty
                """);
            Files.writeString(schema, inputRow.formatted("ready", "empty"));
        }
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile).replace("plugins {", "plugins {\n    java");
        var support = Class.forName("io.github.rahulsom.formal.support.StateTable")
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        var jackson = Class.forName("com.fasterxml.jackson.core.JsonFactory")
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        Files.writeString(buildFile, build + /* language=kotlin */ """
            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies {
                testImplementation(files(uri("%s"), uri("%s")))
                testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
                testImplementation("org.assertj:assertj-core:3.27.7")
            }
            %s {
                exportStates.set(true)
                exportDirectory.set(layout.buildDirectory.dir("custom-exports"))
            }
            tasks.test { useJUnitPlatform() }
            """.formatted(support, jackson, language));
        fixture("StockTest.java", "src/test/java/StockTest.java");

        String task = ":generate" + taskSuffix + "Bindings";
        String verifier = ":" + language + "Check";
        var compile = runner("compileTestJava", "--configuration-cache").build();
        assertOutcome(compile, task, SUCCESS);
        assertOutcome(compile, ":compileTestJava", SUCCESS);
        assertThat(compile.task(verifier)).isNull();

        var tested = runner("test", "--configuration-cache").build();
        assertOutcome(tested, verifier, SUCCESS);
        assertOutcome(tested, ":test", SUCCESS);
        assertThat(Files.isRegularFile(project.resolve("build/test-results/test/TEST-StockTest.xml")))
                .isTrue();
        assertThat(Files.isRegularFile(project.resolve("build/custom-exports/inventory/Stock.states.tsv")))
                .isTrue();
        assertOutputContains(runner("test", "--configuration-cache").build(), "Reusing configuration cache.");

        Files.writeString(plan, Files.readString(plan).replace("output accepted ", "output renamed "));
        var invalid =
                runner("compileTestJava", "--offline", "--configuration-cache").buildAndFail();
        assertOutcome(invalid, task, FAILED);
        assertOutputContains(invalid, "Column 'accepted' is not exported by Stock.export");
        assertThat(invalid.task(verifier)).isNull();

        Files.delete(plan);
        var missing = runner(task, "--offline").buildAndFail();
        assertOutputContains(missing, "Missing @formal.export directives");

        var schemaContents = Files.readString(schema);
        Files.delete(schema);
        var generate = runner(task, "--offline", "--configuration-cache");
        assertThat(generate.build().task(task).getOutcome()).isIn(SUCCESS, NO_SOURCE);
        assertThat(project.resolve("build/generated/sources/" + language + "/test/java/sample/StockState.java"))
                .doesNotExist();
        assertOutcome(generate.build(), task, NO_SOURCE);

        Files.writeString(schema, schemaContents);
        Files.writeString(buildFile, "\n" + language + " { generateBindings.set(false) }\n", StandardOpenOption.APPEND);
        assertOutcome(generate.build(), task, NO_SOURCE);
    }

    @ParameterizedTest
    @CsvSource({"tlaplus, Tlc, tla, tlc", "allium, Allium, allium, alliumCheck", "alloy, Alloy, als, alloyCheck"})
    void infersBindingsAtCompilationWithoutRunningVerifiers(
            String language, String taskSuffix, String extension, String verifier) throws Exception {
        var models = Files.createDirectories(project.resolve("src/main/" + language + "/nested"));
        var model = models.resolve("Stock." + extension);
        switch (language) {
            case "tlaplus" -> {
                writeTlaModel(model, """
                    ---- MODULE Stock ----
                    EXTENDS Integers, Sequences
                    VARIABLES ready,
                              count, labels, bookkeeping
                    Counts == -2..2
                    TypeOK == BindingTypeOK /\\ bookkeeping \\in Nat
                    BindingTypeOK == /\\ ready \\in BOOLEAN
                              /\\ count \\in Counts
                              /\\ labels \\in Seq(STRING)
                    ====
                    """);
                writeTlcConfig(models.resolve("Stock.cfg"), "INVARIANT TypeOK\n");
            }
            case "allium" -> {
                writeAlliumModel(model, """
                    -- allium: 3
                    entity Stock {
                        ready: Boolean
                        labels: ["a", "b"]
                    }
                    """);
                inline(model, "export", "input ready ready\noutput labels labels\n");
                writeAlliumModel(models.resolve("WithoutPlan.allium"), """
                    -- allium: 3
                    entity WithoutPlan {
                        ready: Boolean
                    }
                    """);
            }
            case "alloy" -> {
                writeAlloyModel(model, """
                    sig Stock {}
                    // fun ready: set Stock { Stock }
                    pred ready[x: Stock] { some x }
                    fun labels[x: Stock]: set String { "a" }
                    """);
                inline(model, "export", "output ready ready\nstrings labels labels\n");
            }
            default -> throw new AssertionError(language);
        }
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile).replace("plugins {", "plugins {\n    java");
        var support = Class.forName("io.github.rahulsom.formal.support.StateTable")
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        Files.writeString(buildFile, build + /* language=kotlin */ """
            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies { testImplementation(files(uri("%s"))) }
            %s {
                bindingPackage.set("sample")
                commandLine.set(listOf("never-run-this-verifier"))
                exportStates.set(true)
            }
            """.formatted(support, language));
        var tests = Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(tests.resolve("StockFixture.java"), /* language=JAVA */ """
            import sample.StockState;
            class StockFixture {
                boolean ready(StockState state) { return state.ready(); }
                java.util.List<String> labels(StockState state) { return state.labels(); }
            }
            """);

        String task = ":generate" + taskSuffix + "Bindings";
        var compile =
                runner("compileTestJava", "--offline", "--configuration-cache").build();
        assertOutcome(compile, task, SUCCESS);
        assertOutcome(compile, ":compileTestJava", SUCCESS);
        assertThat(compile.task(":" + verifier)).isNull();
        if (language.equals("tlaplus")) {
            var generated = project.resolve("build/generated/sources/tlc/test/java/sample/StockState.java");
            assertThat(Files.readString(generated).contains("bookkeeping")).isFalse();
        }
        var cached =
                runner("compileTestJava", "--offline", "--configuration-cache").build();
        assertOutputContains(cached, "Reusing configuration cache.");
        assertOutcome(cached, task, TaskOutcome.UP_TO_DATE);

        // An edit to the model invalidates generation. An explicit type can resolve the ambiguity.
        if (language.equals("tlaplus")) {
            Files.writeString(model, Files.readString(model).replace("Seq(STRING)", "UnknownDomain"));
        } else if (language.equals("allium")) {
            Files.writeString(model, Files.readString(model).replace("[\"a\", \"b\"]", "[]"));
        } else {
            Files.writeString(model, Files.readString(model).replace("pred ready", "pred other"));
        }
        var invalid =
                runner("compileTestJava", "--offline", "--configuration-cache").buildAndFail();
        assertOutcome(invalid, task, FAILED);
        assertOutputContains(
                invalid, "Cannot infer type for '" + (language.equals("alloy") ? "ready" : "labels") + "'");
        assertThat(invalid.task(":" + verifier)).isNull();

        inline(model, "binding", """
            ready%s
            labels%s
            """.formatted(
                        language.equals("alloy") ? " boolean" : "", language.equals("alloy") ? "" : " string[]"));
        var overridden =
                runner("compileTestJava", "--offline", "--configuration-cache").build();
        assertOutcome(overridden, task, SUCCESS);
        assertThat(overridden.task(":" + verifier)).isNull();
        if (language.equals("tlaplus")) {
            var generated = project.resolve("build/generated/sources/tlc/test/java/sample/StockState.java");
            assertThat(Files.readString(generated).contains("int count")).isFalse();
        }
    }

    @Test
    void leavesCustomLauncherExportsIntact() throws IOException {
        fixture("Valid.allium", "src/main/allium/Stock.allium");
        var owned = Files.createDirectories(project.resolve("launcher-exports")).resolve("owned.txt");
        Files.writeString(owned, "caller-owned");
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """

            allium {
                commandLine.set(listOf("java", "-version"))
                exportStates.set(true)
                exportDirectory.set(layout.projectDirectory.dir("launcher-exports"))
            }
            """, StandardOpenOption.APPEND);
        for (var attempt = 0; attempt < 2; attempt++) {
            assertOutcome(
                    runner("alliumCheck", "--offline", "--configuration-cache").build(), ":alliumCheck", SUCCESS);
            assertThat(Files.readString(owned)).isEqualTo("caller-owned");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "tlaplus, tlc, Counter.tla, true",
        "alloy, alloyCheck, Stock.als, false",
        "allium, alliumCheck, Stock.allium, true"
    })
    void wiresExportedFilesIntoJavaTests(String language, String verifier, String model, boolean javaFirst)
            throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
            import com.github.rahulsom.formal.VerificationTask

            plugins {
                %s
                id("io.github.rahulsom.formal.%s")
                %s
            }
            repositories { mavenCentral() }
            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies {
                testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
                testImplementation("org.assertj:assertj-core:3.27.7")
            }
            tasks.test {
                useJUnitPlatform()
                systemProperty("expectExports", %s.exportStates.get())
            }
            %s { commandLine.set(listOf("java", layout.projectDirectory.file("Export.java").asFile.absolutePath, exportDirectory.get().asFile.absolutePath)) }
            """.formatted(
                        javaFirst ? "java" : "", language, javaFirst ? "" : "java", language, language));
        Files.writeString(project.resolve("Export.java"), /* language=JAVA */ """
            import java.nio.file.*;
            public class Export {
                public static void main(String[] args) throws Exception {
                    Path directory = Path.of(args[0]);
                    Files.createDirectories(directory.resolve("nested"));
                    for (String name : new String[]{"nested/First.states.dump", "Other.states.tsv"}) {
                        Path file = directory.resolve(name);
                        if (!Files.exists(file)) Files.writeString(file, "fixture");
                    }
                }
            }
            """);
        var sources = Files.createDirectories(project.resolve("src/main/" + language));
        Files.writeString(sources.resolve(model), "fixture");
        if (language.equals("tlaplus")) Files.writeString(sources.resolve("Counter.cfg"), "fixture");
        var tests = Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(tests.resolve("ExportTest.java"), /* language=JAVA */ """
            import org.junit.jupiter.api.Test;
            import static org.assertj.core.api.Assertions.assertThat;
            import java.io.File;
            public class ExportTest {
                @Test public void seesExports() {
                    String directory = System.getProperty("formal.%s.exportDirectory");
                    assertThat(directory != null).isEqualTo(Boolean.getBoolean("expectExports"));
                    if (directory != null) {
                        assertThat(directory).isEqualTo(new File(System.getProperty("expectDirectory", "build/formal/%s")).getAbsolutePath());
                        assertThat(new File(directory, "nested/First.states.dump").isFile()).isTrue();
                        assertThat(new File(directory, "Other.states.tsv").isFile()).isTrue();
                    }
                }
            }
            """.formatted(language, language));
        var disabled = runner("test", "--configuration-cache").build();
        assertOutcome(disabled, ":test", SUCCESS);
        assertThat(disabled.task(":" + verifier)).isNull();
        var directory = Files.createDirectories(project.resolve("build/formal/" + language + "/nested"));
        var dump = Files.writeString(directory.resolve("First.states.dump"), "first");
        var table = Files.writeString(directory.getParent().resolve("Other.states.tsv"), "other");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\n" + language + " { exportStates.set(true) }\n",
                StandardOpenOption.APPEND);
        var enabled = runner("test", "--configuration-cache").build();
        assertOutcome(enabled, ":" + verifier, SUCCESS);
        assertOutcome(enabled, ":test", SUCCESS);
        var cached = runner("test", "--configuration-cache").build();
        assertOutputContains(cached, "Reusing configuration cache.");
        assertOutcome(cached, ":test", TaskOutcome.UP_TO_DATE);
        for (var file : List.of(dump, table)) {
            Files.writeString(file, "changed", StandardOpenOption.APPEND);
            assertOutcome(runner("test", "--configuration-cache").build(), ":test", SUCCESS);
        }
        Files.writeString(directory.resolve("Extra.states.dump"), "new model");
        assertOutcome(runner("test", "--configuration-cache").build(), ":test", SUCCESS);
        Files.writeString(directory.resolve("unrelated.log"), "log");
        assertOutcome(runner("test", "--configuration-cache").build(), ":test", TaskOutcome.UP_TO_DATE);
        Files.delete(directory.resolve("Extra.states.dump"));
        assertOutcome(runner("test", "--configuration-cache").build(), ":test", SUCCESS);

        Files.writeString(
                project.resolve("build.gradle.kts"), /* language=kotlin */
                """

            tasks.named<VerificationTask>("%s") { exportStates.set(false) }
            tasks.test { systemProperty("expectExports", false) }
            """.formatted(verifier),
                StandardOpenOption.APPEND);
        for (var attempt = 0; attempt < 2; attempt++) {
            var taskDisabled = runner("test", "--configuration-cache").build();
            assertThat(taskDisabled.task(":" + verifier)).isNull();
            if (attempt > 0) assertOutputContains(taskDisabled, "Reusing configuration cache.");
        }

        Files.writeString(
                project.resolve("build.gradle.kts"), /* language=kotlin */
                """

            %s { exportStates.set(false) }
            tasks.named<VerificationTask>("%s") { exportStates.set(true) }
            tasks.test { systemProperty("expectExports", true) }
            """.formatted(language, verifier),
                StandardOpenOption.APPEND);
        for (var attempt = 0; attempt < 2; attempt++) {
            var taskEnabled = runner("test", "--configuration-cache").build();
            assertOutcome(taskEnabled, ":" + verifier, SUCCESS);
            if (attempt > 0) assertOutputContains(taskEnabled, "Reusing configuration cache.");
        }

        Files.writeString(
                project.resolve("build.gradle.kts"), /* language=kotlin */
                """

            tasks.named<VerificationTask>("%s") {
                exportDirectory.set(layout.buildDirectory.dir("task-exports"))
                commandLine.set(listOf("java", layout.projectDirectory.file("Export.java").asFile.absolutePath, exportDirectory.get().asFile.absolutePath))
            }
            tasks.test { systemProperty("expectDirectory", "build/task-exports") }
            """.formatted(verifier),
                StandardOpenOption.APPEND);
        for (var attempt = 0; attempt < 2; attempt++) {
            var relocated = runner("test", "--configuration-cache").build();
            assertOutcome(relocated, ":" + verifier, SUCCESS);
            if (attempt > 0) assertOutputContains(relocated, "Reusing configuration cache.");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "tlaplus, org.lamport:tla2tools:99@jar, v99/tla2tools.jar",
        "alloy, org.alloytools:org.alloytools.alloy.dist:99@jar, org/alloytools/org.alloytools.alloy.dist/99/org.alloytools.alloy.dist-99.jar",
        "allium, org.juxt:allium:99:fixture@tar.gz, v99/allium-fixture.tar.gz"
    })
    void resolvesDistributionsFromRepositoryHelpers(String language, String coordinate, String artifact)
            throws IOException {
        var mirror = Files.createDirectories(project.resolve("mirror"));
        var distribution = mirror.resolve(artifact);
        Files.createDirectories(distribution.getParent());
        Files.writeString(distribution, "mirror distribution");
        if (language.equals("alloy")) {
            Files.writeString(distribution.resolveSibling("org.alloytools.alloy.dist-99.pom"), /* language=XML */ """
                <project><modelVersion>4.0.0</modelVersion><groupId>org.alloytools</groupId>
                <artifactId>org.alloytools.alloy.dist</artifactId><version>99</version></project>
                """);
        }
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
            plugins { id("io.github.rahulsom.formal.%s") }
            %s { repository(layout.projectDirectory.dir("mirror").asFile.toURI().toString()) }
            dependencies { add("%sTool", "%s") }
            tasks.register<Copy>("resolveTool") {
                from(configurations.named("%sTool"))
                into(layout.buildDirectory.dir("resolved"))
            }
            """.formatted(
                        language, language, language, coordinate, language));
        assertOutcome(runner("resolveTool", "--configuration-cache").build(), ":resolveTool", SUCCESS);
        assertThat(Files.readString(project.resolve("build/resolved/" + distribution.getFileName())))
                .isEqualTo("mirror distribution");
        var cached = runner("resolveTool", "--configuration-cache").build();
        assertOutputContains(cached, "Reusing configuration cache.");
        assertOutcome(cached, ":resolveTool", TaskOutcome.UP_TO_DATE);
    }

    private void assertVerificationSucceeded(BuildResult result) throws IOException {
        assertOutcome(result, ":alliumCheck", SUCCESS);
        assertOutcome(result, ":tlc", SUCCESS);
        assertOutcome(result, ":alloyCheck", SUCCESS);
        assertReportContains("allium/orders/Orders.allium", "\"command\": \"check\"", "\"diagnostics\": []");
        assertReportContains("tlaplus/models/Counter.cfg", "No error has been found");
        assertReportContains("alloy/orders/Orders.als", " SAT", " UNSAT");
    }

    private void writePassingSpecifications() throws IOException {
        fixture("Valid.allium", "src/main/allium/orders/Orders.allium");
        fixture("Passing.cfg", "src/main/tlaplus/models/Counter.cfg");
        fixture("Counter.tla", "src/main/tlaplus/models/Counter.tla");
        fixture("Passing.als", "src/main/alloy/orders/Orders.als");
    }

    private void assertUsesProxyChecksumHeader(Path archive, String checksum) throws IOException {
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String archivePath = "/mirror/v" + AlliumDistribution.VERSION + "/" + archive.getFileName();
        proxy.createContext(archivePath, exchange -> {
            try (exchange) {
                if (!archivePath.equals(exchange.getRequestURI().getPath())) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.getResponseHeaders().set("X-Checksum-Sha256", checksum);
                if (exchange.getRequestMethod().equals("HEAD")) {
                    exchange.getResponseHeaders().set("Content-Length", Long.toString(Files.size(archive)));
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, Files.size(archive));
                Files.copy(archive, exchange.getResponseBody());
            }
        });
        proxy.start();
        try {
            String proxyUrl = "http://127.0.0.1:" + proxy.getAddress().getPort();
            BuildResult result = runner("alliumCheck", "-Pformal.allium.downloadBaseUrl=" + proxyUrl + "/mirror")
                    .build();
            assertOutcome(result, ":alliumCheck", SUCCESS);
            assertOutputContains(result, proxyUrl + archivePath);
        } finally {
            proxy.stop(0);
        }
    }

    private void useCheckoutSupportLibrary() throws Exception {
        // Exercise the checkout's support library before that version is published.
        var support = TlcStates.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        var jackson = Class.forName("com.fasterxml.jackson.core.JsonFactory")
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI();
        Files.writeString(
                project.resolve("build.gradle.kts"), /* language=kotlin */
                """

            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies { testImplementation(files(uri("%s"), uri("%s"))) }
            """.formatted(support, jackson),
                StandardOpenOption.APPEND);
    }

    private void useSupportLibrary(boolean published) throws IOException {
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile).replace("plugins {", "plugins {\n    java");
        var repository = published ? "maven { url = uri(\"../formal-gradle/build/fixture-support-repository\") }" : "";
        @Language("kotlin")
        String support = """

            repositories {
                %s
                mavenCentral()
            }
            // The fixture uses JavaExec to exercise the test classpath without a test framework.
            tasks.test { enabled = false }
            tasks.register<JavaExec>("verifyStates") {
                dependsOn(tasks.testClasses)
                classpath = sourceSets.test.get().runtimeClasspath
                mainClass.set("SupportSmoke")
            }
            """.formatted(repository);
        Files.writeString(buildFile, build + support);
        fixture("SupportSmoke.java", "src/test/java/SupportSmoke.java");
    }

    private void useUpstreamRepositories() throws IOException {
        appendExample("tool-repositories.settings.gradle.kts", "settings.gradle.kts");
    }

    private Path alliumLauncher() throws IOException {
        try (var files = Files.walk(project.resolve("build/tools/allium/3.10.0"))) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> List.of("allium", "allium.exe")
                            .contains(path.getFileName().toString()))
                    .findFirst()
                    .orElseThrow();
        }
    }

    private GradleRunner runner(String... arguments) {
        return runnerFor(project, arguments).withPluginClasspath();
    }

    private GradleRunner runnerFor(Path directory, String... arguments) {
        var options = new ArrayList<>(List.of(arguments));
        options.addAll(List.of("--console=plain", "--max-workers=2", "--no-watch-fs"));
        return GradleRunner.create()
                .withProjectDir(directory.toFile())
                .withTestKitDir(TEST_KIT_HOME.resolve("shared").toFile())
                .withArguments(options);
    }

    private void fixture(String resource, String filename) throws IOException {
        Path file = project.resolve(filename);
        Files.createDirectories(file.getParent());
        try (var input = resource("verifiers/" + resource)) {
            // Documentation markers are not part of the consumer fixtures.
            var contents = new String(input.readAllBytes(), StandardCharsets.UTF_8)
                    .replaceAll("(?m)^# (?:tag|end)::[\\w-]+\\[\\]\\R?", "");
            Files.writeString(file, contents);
        }
    }

    private void enableTutorialJava() throws IOException {
        try (var example = resource("examples/tutorial-java-plugin.gradle.kts")) {
            var buildFile = project.resolve("build.gradle.kts");
            var snippet = new String(example.readAllBytes(), StandardCharsets.UTF_8);
            Files.writeString(buildFile, Files.readString(buildFile).replace("plugins {", "plugins {\n" + snippet));
        }
    }

    private void appendExample(String example, String filename) throws IOException {
        try (var input = resource("examples/" + example);
                var output = Files.newOutputStream(
                        project.resolve(filename), StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            output.write('\n');
            input.transferTo(output);
        }
    }

    private InputStream resource(String path) {
        var input = getClass().getResourceAsStream("/" + path);
        assertThat(input).as(path).isNotNull();
        return input;
    }

    private Path report(String path) {
        return project.resolve("build/reports").resolve(path);
    }

    private void assertReportContains(String specification, String... fragments) throws IOException {
        String log = Files.readString(report(specification + "/verification.log"));
        for (String fragment : fragments) {
            assertThat(log).as(() -> "Missing " + fragment + " in " + log).contains(fragment);
        }
    }

    private static void assertOutputContains(BuildResult result, String... fragments) {
        for (String fragment : fragments) {
            assertThat(result.getOutput()).as(result::getOutput).contains(fragment);
        }
    }

    private static void assertVerifiersRegistered(BuildResult result) {
        assertOutcome(result, ":alliumCheck", NO_SOURCE);
        assertOutcome(result, ":tlc", NO_SOURCE);
        assertOutcome(result, ":alloyCheck", NO_SOURCE);
    }

    private static void assertOutcome(BuildResult result, String taskPath, TaskOutcome expected) {
        var task = result.task(taskPath);
        assertThat(task).as(result::getOutput).isNotNull();
        assertThat(task.getOutcome()).as(result::getOutput).isEqualTo(expected);
    }

    private static Path writeTlaModel(Path target, @Language("TLA+") String source) throws IOException {
        return Files.writeString(target, source);
    }

    private static Path writeTlcConfig(Path target, @Language("TLC config") String source) throws IOException {
        return Files.writeString(target, source);
    }

    private static Path writeAlloyModel(Path target, @Language("alloy") String source) throws IOException {
        return Files.writeString(target, source);
    }

    private static Path writeAlliumModel(Path target, @Language("allium") String source) throws IOException {
        return Files.writeString(target, source);
    }
}
