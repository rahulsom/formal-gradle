package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TlapsProvisioningTest {
    @TempDir
    Path project;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provisionsTheCompleteBundleAndReusesItOfflineWithConfigurationCache(boolean symlink) throws IOException {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        var proof = consumer();
        enableDirectGitHubDownload();
        var gradleHome = project.resolve("test-kit").toFile();
        var online = runner().withTestKitDir(gradleHome).build();
        assertThat(online.task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(project.resolve("build/reports/tlaps/nested/Proof.tla/verification.log")))
                .contains("All ", " obligations proved.");

        var cached = runner("--offline").withTestKitDir(gradleHome);
        assertThat(cached.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        var reused = cached.build();
        assertThat(reused.getOutput()).contains("Reusing configuration cache.").doesNotContain("Verifying TLAPS");
        assertThat(reused.task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);

        var buildFile = project.resolve("build.gradle.kts");
        var build = Files.readString(buildFile);
        Files.writeString(
                buildFile,
                build
                        + "\nextensions.configure<com.github.rahulsom.formal.TlaPlusExtension>(\"tlaplus\") { tlapsToolSha256.set(\""
                        + "00".repeat(32) + "\") }\n");
        assertThat(cached.buildAndFail().getOutput()).contains("SHA-256 mismatch");
        Files.writeString(buildFile, build);

        // A changed helper must affect the proof even when it isn't selected as a proof target.
        Files.writeString(proof.resolveSibling("Helper.tla"), "---- MODULE Helper ----\nBound == 3\n====\n");
        assertThat(cached.buildAndFail().getOutput()).contains("1 module(s) failed TLAPS proof checking");
        Files.writeString(proof.resolveSibling("Helper.tla"), "---- MODULE Helper ----\nBound == 2\n====\n");

        // Verify the backends too: an intact launcher must not authorize a damaged installation.
        Path backend;
        try (var paths = Files.walk(project.resolve("build/tools/tlaps"))) {
            backend = paths.filter(path -> path.endsWith("backends/bin/z3"))
                    .findFirst()
                    .orElseThrow();
        }
        var outside = Files.writeString(project.resolve("outside-cache"), "external marker");
        if (symlink) {
            Files.delete(backend);
            Files.createSymbolicLink(backend, outside);
        } else {
            // Linux forbids overwriting an executable while a prover still has it open.
            var damaged = Files.writeString(backend.resolveSibling("z3.damaged"), "damaged backend");
            Files.move(damaged, backend, StandardCopyOption.REPLACE_EXISTING);
        }
        assertThat(runner("--offline", "--rerun-tasks")
                        .withTestKitDir(gradleHome)
                        .build()
                        .task(":tlaps")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(Files.size(backend)).isGreaterThan(100_000);
        assertThat(Files.readString(outside)).isEqualTo("external marker");

        Files.writeString(proof, "---- MODULE Proof ----\nTHEOREM FALSE OBVIOUS\n====\n");
        assertThat(cached.buildAndFail().getOutput()).contains("1 module(s) failed TLAPS proof checking");
    }

    @Test
    void validatesTlaPlusCacheReuseAndKeepsTheVerifiedInstallation() throws Exception {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        var proof = consumer();
        var other = Files.createDirectories(proof.getParent().resolveSibling("other"));
        Files.copy(proof, other.resolve("Proof.tla"));
        Files.writeString(other.resolve("Helper.tla"), "---- MODULE Helper ----\nBound == 3\n====\n");
        createProofManagerMirror();
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(
                buildFile,
                Files.readString(buildFile)
                                .replace(
                                        "tlapsRepository()",
                                        "tlapsRepository(layout.projectDirectory.dir(\"mirror\").asFile.toURI().toString())")
                        + /* language=kotlin */ """

                val overlap = providers.gradleProperty("overlappingOutputs").isPresent
                val proofTarget = providers.gradleProperty("proofTarget").getOrElse("nested")
                tasks.named<com.github.rahulsom.formal.TlapsTask>("tlaps") {
                    modules.setFrom(sourceDirectory.file("$proofTarget/Proof.tla"))
                    if (overlap) reportDirectory.set(sourceDirectory.dir("nested"))
                }
                """);
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """

                buildCache { local { directory = file(".gradle/verification-cache") } }
                """, StandardOpenOption.APPEND);
        var environment = new HashMap<>(System.getenv());
        environment.remove("TLAPM_SMT_SOLVER");
        environment.remove("TLAPM_FLATTEN");

        var check = runner("--offline", "--build-cache").withEnvironment(environment);
        assertThat(check.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        Path receipt;
        try (var paths = Files.walk(project.resolve("build/tools/tlaps"))) {
            receipt = paths.filter(path -> path.endsWith(".verified-sha256"))
                    .findFirst()
                    .orElseThrow();
        }
        var report = project.resolve("build/reports/tlaps/nested/Proof.tla/verification.log");
        Files.delete(report);
        assertThat(check.build().task(":tlaps").getOutcome()).isEqualTo(FROM_CACHE);
        assertThat(receipt).isRegularFile();
        assertThat(Files.readString(report)).contains("solver=bundled");

        var invalid = runner("--offline", "--build-cache", "-PoverlappingOutputs")
                .withEnvironment(environment)
                .buildAndFail();
        assertThat(invalid.getOutput()).contains("sourceDirectory and reportDirectory must not overlap");
        assertThat(proof).isRegularFile();

        var override = new HashMap<>(environment);
        override.put("TLAPM_SMT_SOLVER", "fixture solver override");
        assertThat(check.withEnvironment(override).build().task(":tlaps").getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(check.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("solver=fixture solver override");

        var withoutOverride = runner("--offline", "--no-build-cache").withEnvironment(environment);
        assertThat(withoutOverride.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("solver=bundled");
        assertThat(withoutOverride.build().task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);

        var flatten = new HashMap<>(environment);
        flatten.put("TLAPM_FLATTEN", "");
        assertThat(withoutOverride
                        .withEnvironment(flatten)
                        .build()
                        .task(":tlaps")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("flatten=<>");
        assertThat(withoutOverride
                        .withEnvironment(environment)
                        .build()
                        .task(":tlaps")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(Files.readString(report)).contains("flatten=<unset>");

        var differentTarget =
                runner("--offline", "--no-build-cache", "-PproofTarget=other").withEnvironment(environment);
        assertThat(differentTarget.buildAndFail().getOutput()).contains("proof depends on the other helper");
        assertThat(project.resolve("build/reports/tlaps/other/Proof.tla/verification.log"))
                .isRegularFile();
        assertThat(report).doesNotExist();

        var alias = Files.createDirectories(proof.getParent().resolveSibling("alias"))
                .resolve("Proof.tla");
        var validTarget = Path.of("..", "nested", "Proof.tla");
        var failingTarget = Path.of("..", "other", "Proof.tla");
        Files.createSymbolicLink(alias, validTarget);
        var aliased =
                runner("--offline", "--build-cache", "-PproofTarget=alias").withEnvironment(environment);
        assertThat(aliased.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(aliased.build().task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);
        Files.delete(alias);
        Files.createSymbolicLink(alias, failingTarget);
        assertThat(aliased.buildAndFail().getOutput()).contains("proof depends on the other helper");

        Files.delete(alias);
        Files.createSymbolicLink(alias, validTarget);
        assertThat(aliased.build().task(":tlaps").getOutcome()).isEqualTo(FROM_CACHE);
        Files.delete(report);
        Files.delete(alias);
        Files.createSymbolicLink(alias, failingTarget);
        assertThat(aliased.buildAndFail().getOutput()).contains("proof depends on the other helper");
    }

    @Test
    void observesAReplacedRollingAssetWithConfigurationCache() throws Exception {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        consumer();
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(buildFile, Files.readString(buildFile).replace("tlapsRepository()", ""));
        createProofManagerMirror();
        var classifier = TlapsDistribution.forHost().classifier();
        var version = TlapsDistribution.VERSION;
        var fixture =
                project.resolve("mirror").resolve(version).resolve("tlapm-" + version + "-" + classifier + ".tar.gz");
        var gradleHome = project.resolve("test-kit");
        var cache = Files.createDirectories(gradleHome
                .resolve("caches/formal-gradle/tlaps")
                .resolve(version)
                .resolve(classifier));

        var first = Files.copy(fixture, cache.resolve("101.tar.gz"));
        Files.write(cache.resolve("latest"), List.of("101", TlapsDistribution.checksum(first)));
        var build = runner("--offline").withTestKitDir(gradleHome.toFile());
        // With no repositories, Gradle resolution fails even when direct provisioning has a cached asset.
        assertThat(build.buildAndFail().getOutput()).contains("no repositories are defined");
        enableDirectGitHubDownload();
        assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);

        // Change the gzip timestamp without changing the extracted fixture.
        var changed = Files.readAllBytes(fixture);
        changed[4] ^= 1;
        var second = Files.write(cache.resolve("102.tar.gz"), changed);
        assertThat(TlapsDistribution.checksum(second)).isNotEqualTo(TlapsDistribution.checksum(first));
        Files.write(cache.resolve("latest"), List.of("102", TlapsDistribution.checksum(second)));
        assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);
        assertThat(first).doesNotExist();
        assertThat(second).isRegularFile();
        try (var leases = Files.newDirectoryStream(cache, "*.lease")) {
            assertThat(leases).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, " + TlapsDistribution.VERSION, "true, " + TlapsDistribution.VERSION, "false, 1.5.0"})
    void respectsExplicitDependenciesWithDirectDownloadEnabled(boolean suppliedByCallback, String defaultVersion)
            throws Exception {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        consumer();
        var archive = createProofManagerMirror();
        enableDirectGitHubDownload();
        var coordinate = TlapsDistribution.forHost().dependencyNotation(TlapsDistribution.VERSION);
        var declaration = suppliedByCallback ? """
                    configurations.named("tlapsTool") {
                        withDependencies {
                            clear()
                            add(project.dependencies.create("%s"))
                        }
                    }
                    """.formatted(coordinate) : """
                    dependencies { add("tlapsTool", "%s") }
                    """.formatted(coordinate);
        Files.writeString(
                project.resolve("build.gradle.kts"),
                """
                tlaplus {
                    tlapsVersion.set("%s")
                    tlapsToolSha256.set("%s")
                }
                repositories {
                    ivy {
                        url = layout.projectDirectory.dir("mirror").asFile.toURI()
                        patternLayout { artifact("[revision]/[artifact]-[revision]-[classifier].[ext]") }
                        metadataSources { artifact() }
                    }
                }
                """.formatted(defaultVersion, TlapsDistribution.checksum(archive)) + declaration,
                StandardOpenOption.APPEND);
        var build = runner("--offline")
                .withTestKitDir(project.resolve("test-kit").toFile())
                .build();
        assertThat(build.task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
    }

    @ParameterizedTest
    @CsvSource({
        "clear, Expected one verifier distribution on tlapsTool",
        "version, org.tlaplus:tlapm:1.6.1-pre",
        "artifact, tlapm-" + TlapsDistribution.VERSION + "-alternate.tar.gz"
    })
    void respectsMutationsOfTheDefaultDependency(String mutation, String expectedError) throws IOException {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        consumer();
        enableDirectGitHubDownload();
        Files.writeString(project.resolve("build.gradle.kts"), """
                repositories {
                    ivy {
                        url = layout.projectDirectory.dir("mirror").asFile.toURI()
                        patternLayout { artifact("[revision]/[artifact]-[revision]-[classifier].[ext]") }
                        metadataSources { artifact() }
                    }
                }
                configurations.named("tlapsTool") {
                    withDependencies {
                        val tool = single() as ExternalModuleDependency
                        when ("%s") {
                            "clear" -> clear()
                            "version" -> tool.version { strictly("1.6.1-pre") }
                            "artifact" -> tool.artifacts.single().classifier = "alternate"
                        }
                    }
                }
                """.formatted(mutation), StandardOpenOption.APPEND);
        var failed = runner("--offline")
                .withTestKitDir(project.resolve("test-kit").toFile())
                .buildAndFail();
        assertThat(failed.getOutput()).contains(expectedError);
    }

    @Test
    void refreshesOnlineAssetSelectionWithConfigurationCache() throws Exception {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        consumer();
        enableDirectGitHubDownload();
        var archive = createProofManagerMirror();
        var firstBytes = Files.readAllBytes(archive);
        var firstDigest = TlapsDistribution.checksum(archive);
        var secondBytes = firstBytes.clone();
        secondBytes[4] ^= 1;
        Files.write(archive, secondBytes);
        var secondDigest = TlapsDistribution.checksum(archive);
        var metadata = new AtomicReference<>(releaseMetadata(archive, 101, firstDigest));
        var assets = Map.of("/assets/101", firstBytes, "/assets/102", secondBytes);
        var requests = new ConcurrentLinkedQueue<String>();
        var tagPath = "/tags/" + TlapsDistribution.VERSION;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath();
                requests.add(path);
                var bytes = path.equals(tagPath) ? metadata.get() : assets.get(path);
                if (bytes == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var buildFile = project.resolve("build.gradle.kts");
            Files.writeString(
                    buildFile,
                    Files.readString(buildFile).replace("io.github.rahulsom.formal.tlaplus", "tlaps-http-fixture"));
            var fixtureApi =
                    "-PtlapsFixtureApi=http://127.0.0.1:" + server.getAddress().getPort() + "/";
            assertThat(httpFixtureRunner(fixtureApi, "--dry-run").build().getOutput())
                    .contains(":tlaps SKIPPED");
            assertThat(requests).isEmpty();

            var build = httpFixtureRunner(fixtureApi);
            assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
            assertThat(requests).containsExactly(tagPath, "/assets/101");
            var cache = project.resolve("test-kit/caches/formal-gradle/tlaps")
                    .resolve(TlapsDistribution.VERSION)
                    .resolve(TlapsDistribution.forHost().classifier());
            var abandonedDownload = Files.writeString(cache.resolve("download-abandoned.tar.gz"), "partial");
            var abandonedReceipt = Files.writeString(cache.resolve("latest-abandoned.tmp"), "partial");
            var reused = build.build();
            assertThat(reused.getOutput()).contains("Reusing configuration cache.");
            assertThat(reused.task(":tlaps").getOutcome()).isEqualTo(UP_TO_DATE);
            assertThat(requests).containsExactly(tagPath, "/assets/101", tagPath);
            assertThat(abandonedDownload).doesNotExist();
            assertThat(abandonedReceipt).doesNotExist();

            metadata.set(releaseMetadata(archive, 102, firstDigest));
            var rejected = build.buildAndFail();
            assertThat(rejected.getOutput())
                    .contains("Reusing configuration cache.", "SHA-256 mismatch", "/assets/102");
            assertThat(Files.readAllLines(cache.resolve("latest"))).containsExactly("101", firstDigest);
            assertThat(cache.resolve("102.tar.gz")).doesNotExist();

            metadata.set(releaseMetadata(archive, 102, secondDigest));
            var rotated = build.build();
            assertThat(rotated.getOutput()).contains("Reusing configuration cache.");
            assertThat(rotated.task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
            assertThat(requests)
                    .containsExactly(tagPath, "/assets/101", tagPath, tagPath, "/assets/102", tagPath, "/assets/102");
            assertThat(Files.readAllLines(cache.resolve("latest"))).containsExactly("102", secondDigest);
            assertThat(cache.resolve("101.tar.gz")).doesNotExist();
            assertThat(cache.resolve("102.tar.gz")).isRegularFile();

            requests.clear();
            assertThat(httpFixtureRunner(fixtureApi, "--offline")
                            .build()
                            .task(":tlaps")
                            .getOutcome())
                    .isEqualTo(SUCCESS);
            assertThat(requests).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    private static byte[] releaseMetadata(Path archive, int id, String digest) {
        return """
                {"assets":[{"name":"%s","id":%d,"digest":"sha256:%s"}]}
                """.formatted(archive.getFileName(), id, digest).getBytes(StandardCharsets.UTF_8);
    }

    private GradleRunner httpFixtureRunner(String... arguments) throws Exception {
        var runner =
                runner(arguments).withTestKitDir(project.resolve("test-kit").toFile());
        var markers = project.resolve("fixture-plugin");
        var marker = markers.resolve("META-INF/gradle-plugins/tlaps-http-fixture.properties");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "implementation-class=" + HttpFixturePlugin.class.getName() + "\n");
        var classpath = new ArrayList<File>(runner.getPluginClasspath());
        classpath.add(markers.toFile());
        classpath.add(Path.of(HttpFixturePlugin.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toFile());
        return runner.withPluginClasspath(classpath);
    }

    public static class HttpFixturePlugin extends TlaPlusPlugin {
        @Override
        URI tlapsReleasesApi(Project project) {
            return URI.create(project.property("tlapsFixtureApi").toString());
        }
    }

    @Test
    void revalidatesTheDefaultRollingVersionThroughGradleResolution() throws Exception {
        assumeTrue(hasBundledDistribution(), "TLAPS has no bundled distribution for this platform");
        consumer();
        var archive = createProofManagerMirror();
        var initialTimestamp = Instant.parse("2025-01-01T00:00:00Z");
        Files.setLastModifiedTime(archive, FileTime.from(initialTimestamp));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                if (!exchange.getRequestURI()
                        .getPath()
                        .equals("/" + TlapsDistribution.VERSION + "/" + archive.getFileName())) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                var modified = Files.getLastModifiedTime(archive).toInstant().atZone(ZoneOffset.UTC);
                exchange.getResponseHeaders()
                        .set("Last-Modified", DateTimeFormatter.RFC_1123_DATE_TIME.format(modified));
                var size = Files.size(archive);
                if ("HEAD".equals(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Content-Length", Long.toString(size));
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    exchange.sendResponseHeaders(200, size);
                    Files.copy(archive, exchange.getResponseBody());
                }
            }
        });
        server.start();
        try {
            var buildFile = project.resolve("build.gradle.kts");
            Files.writeString(
                    buildFile,
                    Files.readString(buildFile).replace("tlapsRepository()", """
                            tlapsDownloadBaseUrl.set(layout.projectDirectory.dir("mirror").asFile.toURI().toString())
                            """)
                            + """
                    repositories {
                        ivy {
                            url = uri("http://127.0.0.1:%d")
                            isAllowInsecureProtocol = true
                            patternLayout { artifact("[revision]/[artifact]-[revision]-[classifier].[ext]") }
                            metadataSources { artifact() }
                        }
                    }
                    """.formatted(server.getAddress().getPort()));
            var build = runner();
            assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);

            // Republish under the same URL with a different SHA-256 and modification time.
            var changed = Files.readAllBytes(archive);
            changed[4] ^= 1;
            Files.write(archive, changed);
            Files.setLastModifiedTime(archive, FileTime.from(initialTimestamp.plusSeconds(60)));
            assertThat(build.buildAndFail().getOutput()).contains("SHA-256 mismatch");

            Files.writeString(Path.of(archive + ".sha256"), TlapsDistribution.checksum(archive));
            assertThat(build.build().task(":tlaps").getOutcome()).isEqualTo(SUCCESS);
        } finally {
            server.stop(0);
        }
    }

    private Path createProofManagerMirror() throws Exception {
        var bundle = project.resolve("bundle");
        for (var path : List.of(
                "tlapm/lib/tlapm/stdlib/TLAPS.tla",
                "tlapm/lib/tlapm/backends/bin/z3",
                "tlapm/lib/tlapm/backends/bin/ls4",
                "tlapm/lib/tlapm/backends/bin/ptl_to_trp")) {
            var file = bundle.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "");
        }
        var executable = bundle.resolve("tlapm/bin/tlapm");
        Files.createDirectories(executable.getParent());
        Files.writeString(executable, /* language="Shell Script" */ """
                #!/bin/sh
                printf 'solver=%s\\n' "${TLAPM_SMT_SOLVER-bundled}"
                printf 'flatten=<%s>\\n' "${TLAPM_FLATTEN-unset}"
                if grep -q '^Bound == 3$' Helper.tla; then
                    echo "proof depends on the other helper"
                    exit 1
                fi
                """);
        assertThat(executable.toFile().setExecutable(true)).isTrue();
        var version = TlapsDistribution.VERSION;
        var mirror = Files.createDirectories(project.resolve("mirror").resolve(version));
        var archive = mirror.resolve(
                "tlapm-" + version + "-" + TlapsDistribution.forHost().classifier() + ".tar.gz");
        var tar = new ProcessBuilder("tar", "-czf", archive.toString(), "-C", bundle.toString(), "tlapm")
                .redirectErrorStream(true)
                .start();
        var output = new String(tar.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(tar.waitFor()).as(output).isZero();
        Files.writeString(Path.of(archive + ".sha256"), TlapsDistribution.checksum(archive));
        return archive;
    }

    private static boolean hasBundledDistribution() {
        try {
            TlapsDistribution.forHost();
            return true;
        } catch (GradleException unsupported) {
            return false;
        }
    }

    @Test
    void skipsDistributionResolutionWithoutProofSources() throws IOException {
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """
            rootProject.name = "no-proofs"
            """);
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                """);
        assertThat(runner("--offline").build().task(":tlaps").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(Files.exists(project.resolve("build/tools/tlaps"))).isFalse();
    }

    private void enableDirectGitHubDownload() throws IOException {
        var buildFile = project.resolve("build.gradle.kts");
        Files.writeString(buildFile, Files.readString(buildFile).replace("tlapsRepository()", "") + """
                tlaplus {
                    tlapsDirectGitHubDownload.set(true)
                }
                """);
    }

    private Path consumer() throws IOException {
        Files.writeString(project.resolve("settings.gradle.kts"), /* language=kotlin */ """
            rootProject.name = "tlaps-provisioning"
            """);
        Files.writeString(project.resolve("build.gradle.kts"), /* language=kotlin */ """
                plugins { id("io.github.rahulsom.formal.tlaplus") }
                extensions.configure<com.github.rahulsom.formal.TlaPlusExtension>("tlaplus") {
                    tlapsRepository()
                }
                tasks.named<com.github.rahulsom.formal.TlapsTask>("tlaps") {
                    sourceDirectory.set(layout.projectDirectory.dir("proof sources"))
                    modules.setFrom(sourceDirectory.map { it.asFileTree.matching { include("**/Proof.tla") } })
                }
                """);
        var sources = Files.createDirectories(project.resolve("proof sources/nested"));
        Files.writeString(sources.resolve("Helper.tla"), "---- MODULE Helper ----\nBound == 2\n====\n");
        return Files.writeString(sources.resolve("Proof.tla"), /* language=TLA+ */ """
                ---- MODULE Proof ----
                EXTENDS Naturals, TLAPS, Helper
                THEOREM Arithmetic == Bound + 1 = 3
                    BY SMT DEF Bound
                THEOREM Temporal == []TRUE
                    BY PTL
                ====
                """);
    }

    private GradleRunner runner(String... extra) {
        var arguments =
                new ArrayList<>(List.of("tlaps", "--configuration-cache", "--console=plain", "--max-workers=2"));
        arguments.addAll(List.of(extra));
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(Path.of(System.getProperty("formalGradleTestKitHome"))
                        .resolve("tlaps")
                        .toFile())
                .withArguments(arguments);
    }
}
