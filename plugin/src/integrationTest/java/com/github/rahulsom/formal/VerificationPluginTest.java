package com.github.rahulsom.formal;

import static org.gradle.testkit.runner.TaskOutcome.FAILED;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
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
            assertTrue(
                    poms.stream().anyMatch(path -> path.getParent().equals(stagedModule)),
                    () -> "Missing publication under " + stagedModule + "; staged POMs: " + poms);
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
        assertTrue(
                overridden
                        .getOutput()
                        .replace("\r\n", "\n")
                        .contains("io.github.rahulsom:formal-verification-support:0.0.1\n"),
                overridden::getOutput);
        var pom = Files.readString(supportBuild.resolve("build/publications/nebula/pom-default.xml"));
        assertTrue(pom.contains("<groupId>io.github.rahulsom</groupId>"), pom);
        assertTrue(pom.contains("<artifactId>formal-verification-support</artifactId>"), pom);
        assertFalse(pom.contains("<artifactId>gradle-api</artifactId>"), pom);
        assertFalse(pom.contains("<artifactId>junit"), pom);
    }

    @Test
    void skipsAllVerifiersWhenThereAreNoMatchingSources() {
        BuildResult result = runner("check", "--offline").build();

        assertVerifiersRegistered(result);
        assertFalse(Files.exists(project.resolve("build/reports")));
        assertFalse(Files.exists(project.resolve("build/tools")));
    }

    @Test
    void resolvesAndRunsAllThreeVerifiersAndReusesTheToolsOffline() throws IOException {
        useUpstreamRepositories();
        BuildResult empty = runner("check", "--configuration-cache").build();
        assertOutcome(empty, ":tlc", NO_SOURCE);
        assertOutcome(empty, ":alloyCheck", NO_SOURCE);

        writePassingSpecifications();

        assertFalse(Files.exists(project.resolve("build/tools")));
        BuildResult online = runner("check", "--configuration-cache").build();
        assertVerificationSucceeded(online);
        assertOutputContains(online, "Verifying Allium 3.10.0 checksum from");
        assertFalse(Files.exists(project.resolve("build/tools/tlaplus")));
        assertFalse(Files.exists(project.resolve("build/tools/alloy")));
        assertTrue(Files.isExecutable(alliumLauncher()));
        assertTrue(Files.isRegularFile(report("alloy/orders/Orders.als/results/receipt.json")));

        BuildResult cached = runner("check", "--configuration-cache").build();
        assertVerificationSucceeded(cached);
        assertOutputContains(cached, "Reusing configuration cache.");
        assertFalse(cached.getOutput().contains("Verifying Allium "), cached::getOutput);

        // Use the same provisioned tools for rejected inputs and keep checking after each failure.
        fixture("UnusedEntity.allium", "src/main/allium/orders/Orders.allium");
        fixture("Valid.allium", "src/main/allium/orders/Second.allium");
        fixture("Failing.cfg", "src/main/tlaplus/models/Counter.cfg");
        fixture("Failing.als", "src/main/alloy/orders/Orders.als");
        BuildResult offline = runner("check", "--offline", "--continue", "--configuration-cache")
                .buildAndFail();

        assertFalse(offline.getOutput().contains("Verifying Allium "), offline::getOutput);
        assertOutcome(offline, ":alliumCheck", FAILED);
        assertOutcome(offline, ":tlc", FAILED);
        assertOutcome(offline, ":alloyCheck", FAILED);
        assertOutputContains(offline, "Orders.allium failed", "Counter.cfg failed", "Orders.als failed");
        assertReportContains("allium/orders/Orders.allium", "allium.entity.unused");
        assertReportContains("allium/orders/Second.allium", "\"diagnostics\": []");
        assertReportContains("tlaplus/models/Counter.cfg", "Invariant AlwaysZero is violated");
        assertReportContains("alloy/orders/Orders.als", "satisfied against expectation");

        try (var files = Files.list(project.resolve("src/main/tlaplus/models"))) {
            assertEquals(
                    List.of("Counter.cfg", "Counter.tla"),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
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
        assertTrue(Files.isDirectory(project.resolve("build/tools/allium/3.9.0")));
        assertFalse(Files.exists(project.resolve("build/tools/allium/3.10.0")));

        fixture("Failing.cfg", "src/main/tlaplus/models/Counter.cfg");
        BuildResult failedTlc = runner("tlc", "--offline").buildAndFail();
        assertOutcome(failedTlc, ":tlc", FAILED);
        assertReportContains("tlaplus/models/Counter.cfg", "Invariant AlwaysZero is violated");
        try (var files = Files.list(project.resolve("src/main/tlaplus/models"))) {
            assertEquals(
                    List.of("Counter.cfg", "Counter.tla"),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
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
        assertFalse(Files.exists(project.resolve("build/tools/tlaplus")));
        assertFalse(Files.exists(project.resolve("build/tools/alloy")));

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
        assertTrue(Files.isRegularFile(project.resolve("tools/tla2tools.jar")));

        BuildResult local = runner("tlc", "alloyCheck", "--offline").build();
        assertOutcome(local, ":tlc", SUCCESS);
        assertOutcome(local, ":alloyCheck", SUCCESS);
        assertReportContains("tlaplus/models/Counter.cfg", "No error has been found");
        assertFalse(Files.exists(report("alloy/lib/Helper.als")));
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
        assertFalse(Files.exists(project.resolve("build/tools")));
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
            assertEquals(
                    List.of(report("allium/core/Current.allium/verification.log")),
                    reports.filter(Files::isRegularFile).toList());
        }
    }

    @Test
    void reportsMissingTlaPlusModuleWithoutDownloadingTheVerifier() throws IOException {
        fixture("Passing.cfg", "src/main/tlaplus/Orphan.cfg");

        BuildResult result = runner("tlc", "--offline").buildAndFail();

        assertOutcome(result, ":tlc", FAILED);
        assertEquals(
                "Missing TLA+ module Orphan.tla" + System.lineSeparator(),
                Files.readString(report("tlaplus/Orphan.cfg/verification.log")));
        assertFalse(Files.exists(project.resolve("build/tools")));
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
            }
            """, StandardOpenOption.APPEND);
        assertOutcome(runner("tlc", "--configuration-cache").build(), ":tlc", SUCCESS);
        assertTrue(Files.isRegularFile(project.resolve("build/formal/tlaplus/warehouse.tla/Stock.states.dump")));
        assertReportContains("tlaplus/warehouse.tla/Stock/Unlocked.counterexample.cfg", "Invariant Empty is violated");
        assertReportContains(
                "tlaplus/warehouse.tla/Stock/Initial.counterexample.cfg",
                "Invariant InitiallyUnsafe is violated by the initial state:");
        var cached = runner("tlc", "--configuration-cache").build();
        assertOutcome(cached, ":tlc", SUCCESS);
        assertOutputContains(cached, "Reusing configuration cache.");
        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile);
        Files.writeString(buildFile, "\ntlaplus { toolSha256.set(\"incorrect-digest\") }\n", StandardOpenOption.APPEND);
        assertOutputContains(runner("tlc", "--offline").buildAndFail(), "Verifier checksum mismatch");
        Files.writeString(buildFile, build);
        Files.writeString(counterexample, "INIT Init\nNEXT Next\nINVARIANT Safe\n");
        assertOutcome(runner("tlc", "--offline", "--configuration-cache").buildAndFail(), ":tlc", FAILED);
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
        assertTrue(table.contains("ready\tTRUE\t[\"shelf.csv\"]"), table);
        assertTrue(table.contains("empty\tFALSE\t[\"empty.csv\"]"), table);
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
            assertTrue(Files.isRegularFile(report("allium/warehouse/Stock.allium/" + command + ".json")));
        }
        assertTrue(Files.readString(report("allium/warehouse/Stock.allium/parse.json"))
                .contains("\"module\""));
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
        assertEquals(List.of("blocked\taccepted", "FALSE\tTRUE", "TRUE\tFALSE"), Files.readAllLines(exported));
        assertTrue(Files.readString(
                        report("allium/warehouse/Stock.allium/Stock-without-require_veto.allium.counterexample.tsv"))
                .contains("TRUE\tTRUE"));
        assertTrue(Files.exists(report("allium/warehouse/Stock.allium/parse.json")));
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
    void generatesBindingsIndependentlyOfTlcAndRemovesDeletedBindings() throws IOException {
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
        assertEquals(null, first.task(":tlc"));
        var javaSource = Files.readString(source);
        assertTrue(javaSource.contains("int count, List<Action> actions"));
        assertTrue(javaSource.contains("\"inventory/Stock.tla\""));
        assertTrue(javaSource.contains("case \"add\" -> ADD;"));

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
        assertFalse(Files.exists(source));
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
            }
            %s {
                exportStates.set(true)
                exportDirectory.set(layout.buildDirectory.dir("custom-exports"))
            }
            """.formatted(support, jackson, language));
        var tests = Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(tests.resolve("StockTest.java"), """
            import org.junit.Test;
            import static org.junit.Assert.*;
            import sample.StockState;

            public class StockTest {
                @Test public void replaysTypedRows() {
                    try (var states = StockState.stream()) {
                        var rows = states.toList();
                        assertEquals(2, rows.size());
                        var first = rows.stream().filter(StockState::accepted).findFirst().orElseThrow();
                        assertEquals(StockState.Label.FIRST, first.label());
                        assertTrue(first.contents().contains("build.gradle"));
                        var second = rows.stream().filter(row -> !row.accepted()).findFirst().orElseThrow();
                        assertEquals(StockState.Label.SECOND, second.label());
                        assertEquals(java.util.List.of("src/App.java"), second.contents());
                    }
                }
            }
            """);

        String task = ":generate" + taskSuffix + "Bindings";
        String verifier = ":" + language + "Check";
        var compile = runner("compileTestJava", "--configuration-cache").build();
        assertOutcome(compile, task, SUCCESS);
        assertOutcome(compile, ":compileTestJava", SUCCESS);
        assertEquals(null, compile.task(verifier));

        var tested = runner("test", "--configuration-cache").build();
        assertOutcome(tested, verifier, SUCCESS);
        assertOutcome(tested, ":test", SUCCESS);
        assertTrue(Files.isRegularFile(project.resolve("build/test-results/test/TEST-StockTest.xml")));
        assertTrue(Files.isRegularFile(project.resolve("build/custom-exports/inventory/Stock.states.tsv")));
        assertOutputContains(runner("test", "--configuration-cache").build(), "Reusing configuration cache.");

        Files.writeString(plan, Files.readString(plan).replace("output accepted ", "output renamed "));
        var invalid =
                runner("compileTestJava", "--offline", "--configuration-cache").buildAndFail();
        assertOutcome(invalid, task, FAILED);
        assertOutputContains(invalid, "Column 'accepted' is not exported by Stock.export");
        assertEquals(null, invalid.task(verifier));

        Files.delete(plan);
        var missing = runner(task, "--offline").buildAndFail();
        assertOutputContains(missing, "Missing sibling export plan Stock.export");

        Files.writeString(buildFile, "\n" + language + " { generateBindings.set(false) }\n", StandardOpenOption.APPEND);
        assertOutcome(runner(task, "--offline").build(), task, SUCCESS);
        assertFalse(Files.exists(
                project.resolve("build/generated/sources/" + language + "/test/java/sample/StockState.java")));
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
        assertEquals(null, compile.task(":" + verifier));
        if (language.equals("tlaplus")) {
            var generated = project.resolve("build/generated/sources/tlc/test/java/sample/StockState.java");
            assertFalse(Files.readString(generated).contains("bookkeeping"));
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
        assertEquals(null, invalid.task(":" + verifier));

        Files.writeString(models.resolve("Stock.bindings"), """
            ready%s
            labels%s
            """.formatted(
                        language.equals("alloy") ? " boolean" : "", language.equals("alloy") ? "" : " string[]"));
        var overridden =
                runner("compileTestJava", "--offline", "--configuration-cache").build();
        assertOutcome(overridden, task, SUCCESS);
        assertEquals(null, overridden.task(":" + verifier));
        if (language.equals("tlaplus")) {
            var generated = project.resolve("build/generated/sources/tlc/test/java/sample/StockState.java");
            assertFalse(Files.readString(generated).contains("int count"));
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
            assertEquals("caller-owned", Files.readString(owned));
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
            dependencies { testImplementation("junit:junit:4.13.2") }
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
            import static org.junit.Assert.*;
            import java.io.File;
            public class ExportTest {
                @Test public void seesExports() {
                    String directory = System.getProperty("formal.%s.exportDirectory");
                    assertEquals(Boolean.getBoolean("expectExports"), directory != null);
                    if (directory != null) {
                        assertEquals(new File("build/formal/%s").getAbsolutePath(), directory);
                        assertTrue(new File(directory, "nested/First.states.dump").isFile());
                        assertTrue(new File(directory, "Other.states.tsv").isFile());
                    }
                }
            }
            """.formatted(language, language));
        var disabled = runner("test", "--configuration-cache").build();
        assertOutcome(disabled, ":test", SUCCESS);
        assertEquals(null, disabled.task(":" + verifier));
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
        assertEquals(
                "mirror distribution",
                Files.readString(project.resolve("build/resolved/" + distribution.getFileName())));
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
        assertNotNull(input, path);
        return input;
    }

    private Path report(String path) {
        return project.resolve("build/reports").resolve(path);
    }

    private void assertReportContains(String specification, String... fragments) throws IOException {
        String log = Files.readString(report(specification + "/verification.log"));
        for (String fragment : fragments) {
            assertTrue(log.contains(fragment), () -> "Missing " + fragment + " in " + log);
        }
    }

    private static void assertOutputContains(BuildResult result, String... fragments) {
        for (String fragment : fragments) {
            assertTrue(result.getOutput().contains(fragment), result::getOutput);
        }
    }

    private static void assertVerifiersRegistered(BuildResult result) {
        assertOutcome(result, ":alliumCheck", NO_SOURCE);
        assertOutcome(result, ":tlc", NO_SOURCE);
        assertOutcome(result, ":alloyCheck", NO_SOURCE);
    }

    private static void assertOutcome(BuildResult result, String taskPath, TaskOutcome expected) {
        var task = result.task(taskPath);
        assertNotNull(task, result::getOutput);
        assertEquals(expected, task.getOutcome(), result::getOutput);
    }
}
