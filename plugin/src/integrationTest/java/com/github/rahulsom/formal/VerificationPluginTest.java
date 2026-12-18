package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;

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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import javax.tools.ToolProvider;
import org.gradle.testkit.runner.BuildResult;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
        String settings = "rootProject.name = \"verification-consumer\"\n";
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
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\ndependencies { testImplementation(\"io.github.rahulsom:formal-verification-support:0.0.1\") }\n",
                StandardOpenOption.APPEND);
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
        Files.writeString(project.resolve("build.gradle.kts"), """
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

    @Test
    void configurationCacheObservesChangesToImportedModules() throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                tlaplus { repository(); exportStates.set(true) }
                """);
        var source = Files.createDirectories(project.resolve("src/main/tlaplus"));
        var helper = source.resolve("Bounds.tla");
        Files.writeString(helper, "---- MODULE Bounds ----\nMaximum == 1\n====\n");
        Files.writeString(source.resolve("Counter.tla"), """
                ---- MODULE Counter ----
                EXTENDS Naturals, Bounds
                VARIABLE count
                Init == count = 0
                Next == count' = 1
                Safe == count <= Maximum
                ====
                """);
        Files.writeString(source.resolve("Counter.cfg"), "INIT Init\nNEXT Next\nINVARIANT Safe\n");
        assertOutcome(runner("tlc", "--configuration-cache").build(), ":tlc", SUCCESS);
        Files.writeString(helper, "---- MODULE Bounds ----\nMaximum == 0\n====\n");
        var changed = runner("tlc", "--configuration-cache").buildAndFail();
        assertOutputContains(changed, "Reusing configuration cache.");
        assertOutcome(changed, ":tlc", FAILED);
        assertReportContains("tlaplus/Counter.cfg", "Invariant Safe is violated");
        assertThat(hasFiles(project.resolve("build/formal/tlaplus"))).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"tlaplus,tlc", "alloy,alloyCheck", "allium,alliumCheck"})
    void publishesExportsOnlyForSuccessfulCurrentModels(String language, String task) throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), """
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
                Files.writeString(source.resolve("Stock.als"), """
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
        useUpstreamRepositories();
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
        assertVerificationSucceeded(cached);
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
        String settingsWithoutRepositories = "rootProject.name = \"verification-consumer\"\n";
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
    void filtersTlcCasesWithAnExistingBinding() throws Exception {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/tlaplus/inventory"));
        Files.writeString(models.resolve("Stock.tla"), """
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
        Files.writeString(models.resolve("Stock.cfg"), "INIT Init\nNEXT Next\nINVARIANT TypeOK\n");
        Files.writeString(models.resolve("Stock.bindings"), "package sample\ncount int\n");

        var scenarios = Files.createDirectories(models.resolve("Stock"));
        Files.writeString(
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
        Files.writeString(buildFile, build + """

            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies {
                testImplementation(files(uri("%s"), uri("%s")))
                testImplementation("junit:junit:4.13.2")
            }
            tlaplus { exportStates.set(true); exportCounterexamples.set(true) }
            """.formatted(support, jackson));

        var tests = Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(tests.resolve("StockCasesTest.java"), """
            import java.util.List;
            import org.junit.Test;
            import sample.StockCases;
            import sample.StockState;
            import static org.junit.Assert.assertEquals;
            import static org.junit.Assert.assertTrue;

            public class StockCasesTest {
                @Test public void replaysCases() {
                    try (var original = StockState.stream()) {
                        assertTrue(original.count() > 2);
                    }
                    try (var done = StockCases.matching(state -> state.bool("done")).distinct()) {
                        assertEquals(List.of(1, 2), done.map(StockState::count).sorted().toList());
                    }
                    try (var witness = StockState.counterexample("inventory/Stock/Incomplete.counterexample.cfg")) {
                        var trace = witness.toList();
                        assertEquals(2, trace.size());
                        assertEquals(trace.get(0), trace.get(1));
                    }
                    try (var matching = StockCases.matching(state -> !state.bool("done") && state.integer("record") == 2)) {
                        assertEquals(List.of(1, 2), matching.map(StockState::count).sorted().toList());
                    }
                }
            }
            """);
        var result = runner("test", "--configuration-cache").build();
        assertOutcome(result, ":tlc", SUCCESS);
        assertOutcome(result, ":generateTlcBindings", SUCCESS);
        assertOutcome(result, ":test", SUCCESS);
    }

    @Test
    void verifiesGroupedTlcScenariosExportsStatesAndRejectsMissingCounterexamples() throws IOException {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/tlaplus/warehouse.tla"));
        Files.writeString(models.resolve("Stock.tla"), """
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
        Files.writeString(models.resolve("Stock.cfg"), "INIT Init\nNEXT Next\nINVARIANT Safe\n");
        var scenarios = Files.createDirectories(models.resolve("Stock"));
        var counterexample = scenarios.resolve("Unlocked.counterexample.cfg");
        Files.writeString(counterexample, "INIT Init\nNEXT Next\nINVARIANT Empty\n");
        Files.writeString(
                scenarios.resolve("Initial.counterexample.cfg"), "INIT Init\nNEXT Next\nINVARIANT InitiallyUnsafe\n");
        Files.writeString(project.resolve("build.gradle.kts"), """

            tlaplus {
                exportStates.set(true)
                exportCounterexamples.set(true)
            }
            """, StandardOpenOption.APPEND);
        assertOutcome(runner("tlc", "--configuration-cache").build(), ":tlc", SUCCESS);
        assertThat(project.resolve("build/formal/tlaplus/warehouse.tla/Stock.states.dump"))
                .isRegularFile();
        var traces = project.resolve("build/formal/tlaplus/warehouse.tla/Stock");
        assertThat(TlcStates.read(traces.resolve("Unlocked.counterexample.dump"), List.of("count")))
                .extracting(state -> state.get("count"))
                .containsExactly("0", "1");
        assertThat(TlcStates.read(traces.resolve("Initial.counterexample.dump"), List.of("count")))
                .extracting(state -> state.get("count"))
                .containsExactly("0");
        assertReportContains("tlaplus/warehouse.tla/Stock/Unlocked.counterexample.cfg", "Invariant Empty is violated");
        assertReportContains(
                "tlaplus/warehouse.tla/Stock/Initial.counterexample.cfg",
                "Invariant InitiallyUnsafe is violated by the initial state:");
        var cached = runner("tlc", "--configuration-cache").build();
        assertOutcome(cached, ":tlc", SUCCESS);
        assertOutputContains(cached, "Reusing configuration cache.");
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile);
        Files.writeString(buildFile, build.replace("exportStates.set(true)", "exportStates.set(false)"));
        assertOutcome(runner("tlc", "--offline").build(), ":tlc", SUCCESS);
        assertThat(project.resolve("build/formal/tlaplus/warehouse.tla/Stock.states.dump"))
                .doesNotExist();
        assertThat(traces.resolve("Unlocked.counterexample.dump")).isRegularFile();
        Files.writeString(buildFile, build);
        Files.writeString(buildFile, "\ntlaplus { toolSha256.set(\"incorrect-digest\") }\n", StandardOpenOption.APPEND);
        assertOutputContains(runner("tlc", "--offline").buildAndFail(), "Verifier checksum mismatch");
        Files.writeString(buildFile, build + """
            tlaplus { arguments.addAll("-dfid", "1") }
            """);
        assertOutputContains(
                runner("tlc", "--offline").buildAndFail(),
                "TLC counterexample exports require full traces without -dfid");
        Files.writeString(buildFile, build);
        Files.writeString(counterexample, "INIT Init\nNEXT Next\nALIAS Projected\nINVARIANT Empty\n");
        assertOutputContains(
                runner("tlc", "--offline").buildAndFail(),
                "TLC counterexample exports require a configuration without ALIAS");
        assertThat(traces).doesNotExist();
        Files.writeString(counterexample, "INIT Init\nNEXT Next\nINVARIANT Safe\n");
        assertOutcome(runner("tlc", "--offline", "--configuration-cache").buildAndFail(), ":tlc", FAILED);
        assertThat(traces).doesNotExist();
    }

    @Test
    void runsAlloyExpectationsAndTypedExportsInAnIsolatedJvm() throws IOException {
        useUpstreamRepositories();
        var models = Files.createDirectories(project.resolve("src/main/alloy/warehouse"));
        var model = models.resolve("Stock.als");
        Files.writeString(model, """
            abstract sig Availability {}
            one sig InStock, SoldOut extends Availability {}
            pred available[x: Availability] { x = InStock }
            fun artifacts[x: Availability]: set String { x = InStock => "shelf.csv" else "empty.csv" }
            pred Export { all x: Availability | some artifacts[x] }
            run Export for 2 expect 1
            """);
        Files.writeString(
                models.resolve("Stock.export"),
                "input availability Availability\noutput available available\nstrings contents artifacts availability\nmap availability InStock=ready SoldOut=empty\n");
        Files.writeString(project.resolve("build.gradle.kts"), """

            alloy {
                requireExpectations.set(true)
                exportStates.set(true)
            }
            """, StandardOpenOption.APPEND);
        assertOutcome(runner("alloyCheck", "--configuration-cache").build(), ":alloyCheck", SUCCESS);
        var table = Files.readString(project.resolve("build/formal/alloy/warehouse/Stock.states.tsv"));
        assertThat(table).as(table).contains("ready\tTRUE\t[\"shelf.csv\"]");
        assertThat(table).as(table).contains("empty\tFALSE\t[\"empty.csv\"]");
        var cached = runner("alloyCheck", "--configuration-cache").build();
        assertOutputContains(cached, "Reusing configuration cache.");
        Files.writeString(model, "sig Item {} run { some Item } for 1 expect 0");
        assertOutcome(runner("alloyCheck", "--offline").buildAndFail(), ":alloyCheck", FAILED);
    }

    @Test
    void runsAlliumAnalysisAndExportsItsParsedAst() throws IOException {
        useUpstreamRepositories();
        fixture("Valid.allium", "src/main/allium/warehouse/Stock.allium");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\nallium { commands.set(listOf(\"check\", \"analyse\", \"plan\", \"parse\")) }\n",
                StandardOpenOption.APPEND);
        assertOutcome(runner("alliumCheck", "--configuration-cache").build(), ":alliumCheck", SUCCESS);
        for (var command : List.of("analyse", "plan", "parse")) {
            assertThat(report("allium/warehouse/Stock.allium/" + command + ".json"))
                    .isRegularFile();
        }
        assertThat(Files.readString(report("allium/warehouse/Stock.allium/parse.json")))
                .contains("\"module\"");
        var cached = runner("alliumCheck", "--configuration-cache").build();
        assertOutcome(cached, ":alliumCheck", SUCCESS);
        assertOutputContains(cached, "Reusing configuration cache.");
    }

    @Test
    void verifiesFiniteAlliumSnapshotsAndMutationsWithoutConsumerJavaCode() throws IOException {
        useUpstreamRepositories();
        fixture("Snapshot.allium", "src/main/allium/warehouse/Stock.allium");
        var models = project.resolve("src/main/allium/warehouse");
        Files.writeString(models.resolve("Stock.export"), """
            initial phase inputs
            initial passed false
            input blocked veto
            output accepted passed
            coverage passed
            witness Allowed veto=false,passed=true
            """);
        Files.writeString(models.resolve("Stock.mutations"), "require_veto Veto\n");
        Files.writeString(
                project.resolve("build.gradle.kts"),
                "\nallium { exportStates.set(true) }\n",
                StandardOpenOption.APPEND);
        var result = runner("alliumCheck", "--configuration-cache").build();
        assertOutcome(result, ":alliumCheck", SUCCESS);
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
        assertOutputContains(invalid, "Unknown expected invariant: MissingInvariant");
        Files.delete(models.resolve("Stock.export"));
        var missing = runner("alliumCheck", "--offline").buildAndFail();
        assertOutputContains(missing, "requires a sibling .export plan");
    }

    @Test
    void generatesBindingsIndependentlyOfTlcAndRemovesDeletedBindings() throws Exception {
        Files.writeString(project.resolve("build.gradle.kts"), """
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
        Files.writeString(schema, """
            package sample
            count int
            actions enum[] Action ADD=add REMOVE=remove
            """);
        var source = project.resolve("build/generated/sources/tlc/test/java/sample/StockState.java");
        var first = runner("generateTlcBindings", "--offline", "--configuration-cache")
                .build();
        assertOutcome(first, ":generateTlcBindings", SUCCESS);
        assertThat(first.task(":tlc")).isNull();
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

        var second = runner("generateTlcBindings", "--offline", "--configuration-cache")
                .build();
        assertOutputContains(second, "Reusing configuration cache.");
        assertOutcome(second, ":generateTlcBindings", TaskOutcome.UP_TO_DATE);

        Files.delete(schema);
        assertOutcome(
                runner("generateTlcBindings", "--offline", "--configuration-cache")
                        .build(),
                ":generateTlcBindings",
                SUCCESS);
        assertThat(Files.exists(source)).isFalse();
        assertThat(source.resolveSibling("StockCases.java")).doesNotExist();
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
            Files.writeString(models.resolve("Stock." + extension), """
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
        Files.writeString(buildFile, build + """
            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies {
                testImplementation(files(uri("%s"), uri("%s")))
                testImplementation("junit:junit:4.13.2")
                testImplementation("org.assertj:assertj-core:3.27.7")
            }
            %s {
                exportStates.set(true)
                exportDirectory.set(layout.buildDirectory.dir("custom-exports"))
            }
            """.formatted(support, jackson, language));
        var tests = Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(tests.resolve("StockTest.java"), """
            import org.junit.Test;
            import static org.assertj.core.api.Assertions.assertThat;
            import sample.StockState;

            public class StockTest {
                @Test public void replaysTypedRows() {
                    try (var states = StockState.stream()) {
                        var rows = states.toList();
                        assertThat(rows).hasSize(2);
                        var first = rows.stream().filter(StockState::accepted).findFirst().orElseThrow();
                        assertThat(first.label()).isEqualTo(StockState.Label.FIRST);
                        assertThat(first.contents().contains("build.gradle")).isTrue();
                        var second = rows.stream().filter(row -> !row.accepted()).findFirst().orElseThrow();
                        assertThat(second.label()).isEqualTo(StockState.Label.SECOND);
                        assertThat(second.contents()).isEqualTo(java.util.List.of("src/App.java"));
                    }
                }
            }
            """);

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
        assertOutputContains(missing, "Missing sibling export plan Stock.export");

        Files.writeString(buildFile, "\n" + language + " { generateBindings.set(false) }\n", StandardOpenOption.APPEND);
        assertOutcome(runner(task, "--offline").build(), task, SUCCESS);
        assertThat(Files.exists(
                        project.resolve("build/generated/sources/" + language + "/test/java/sample/StockState.java")))
                .isFalse();
    }

    @ParameterizedTest
    @CsvSource({"tlaplus, Tlc, tla, tlc", "allium, Allium, allium, alliumCheck", "alloy, Alloy, als, alloyCheck"})
    void infersBindingsAtCompilationWithoutRunningVerifiers(
            String language, String taskSuffix, String extension, String verifier) throws Exception {
        var models = Files.createDirectories(project.resolve("src/main/" + language + "/nested"));
        var model = models.resolve("Stock." + extension);
        var plan = models.resolve("Stock.export");
        switch (language) {
            case "tlaplus" -> {
                Files.writeString(model, """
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
                Files.writeString(models.resolve("Stock.cfg"), "INVARIANT TypeOK\n");
            }
            case "allium" -> {
                Files.writeString(model, """
                    -- allium: 3
                    entity Stock {
                        ready: Boolean
                        labels: ["a", "b"]
                    }
                    """);
                Files.writeString(plan, "input ready ready\noutput labels labels\n");
            }
            case "alloy" -> {
                Files.writeString(model, """
                    sig Stock {}
                    // fun ready: set Stock { Stock }
                    pred ready[x: Stock] { some x }
                    fun labels[x: Stock]: set String { "a" }
                    """);
                Files.writeString(plan, "output ready ready\nstrings labels labels\n");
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
        Files.writeString(buildFile, build + """
            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies { testImplementation(files(uri("%s"))) }
            %s {
                bindingPackage.set("sample")
                commandLine.set(listOf("never-run-this-verifier"))
                exportStates.set(true)
            }
            """.formatted(support, language));
        var tests = Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(tests.resolve("StockFixture.java"), """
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

        Files.writeString(models.resolve("Stock.bindings"), """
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
        Files.writeString(project.resolve("build.gradle.kts"), """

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
        Files.writeString(project.resolve("build.gradle.kts"), """
            plugins {
                %s
                id("io.github.rahulsom.formal.%s")
                %s
            }
            repositories { mavenCentral() }
            configurations.named("formalVerificationSupport") { dependencies.clear() }
            dependencies { testImplementation("junit:junit:4.13.2"); testImplementation("org.assertj:assertj-core:3.27.7") }
            tasks.test { systemProperty("expectExports", %s.exportStates.get()) }
            %s { commandLine.set(listOf("java", layout.projectDirectory.file("Export.java").asFile.absolutePath, exportDirectory.get().asFile.absolutePath)) }
            """.formatted(
                        javaFirst ? "java" : "", language, javaFirst ? "" : "java", language, language));
        Files.writeString(project.resolve("Export.java"), """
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
        Files.writeString(tests.resolve("ExportTest.java"), """
            import org.junit.Test;
            import static org.assertj.core.api.Assertions.assertThat;
            import java.io.File;
            public class ExportTest {
                @Test public void seesExports() {
                    String directory = System.getProperty("formal.%s.exportDirectory");
                    assertThat(directory != null).isEqualTo(Boolean.getBoolean("expectExports"));
                    if (directory != null) {
                        assertThat(directory).isEqualTo(new File("build/formal/%s").getAbsolutePath());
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
            Files.writeString(distribution.resolveSibling("org.alloytools.alloy.dist-99.pom"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>org.alloytools</groupId>
                <artifactId>org.alloytools.alloy.dist</artifactId><version>99</version></project>
                """);
        }
        Files.writeString(
                project.resolve("build.gradle.kts"), """
            plugins { id("io.github.rahulsom.formal.%s") }
            %s { repository(layout.projectDirectory.dir("mirror").asFile.toURI().toString()) }
            dependencies { add("%sTool", "%s") }
            tasks.register<Copy>("resolveTool") {
                from(configurations.named("%sTool"))
                into(layout.buildDirectory.dir("resolved"))
            }
            """.formatted(language, language, language, coordinate, language));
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
            Files.copy(input, file, StandardCopyOption.REPLACE_EXISTING);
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
}
