package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.FROM_CACHE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvidencePublicationConformanceTest {
    @TempDir
    Path project;

    @Test
    void testConsumesOnlyCompleteCurrentExportsAfterExecutionAndCacheRestore() throws IOException {
        var expected =
                SelfVerification.states("EvidencePublication", "scenario", "phase", "published", "consumed").stream()
                        .filter(state -> List.of("failed", "finished").contains(state.get("phase")))
                        .distinct()
                        .collect(Collectors.toMap(state -> state.get("scenario"), state -> state));
        assertThat(expected)
                .containsOnlyKeys("unchanged", "changed", "lateFailure", "cancelled", "publishFailure", "disabled");

        write("settings.gradle.kts", /* language=kotlin */ """
                rootProject.name = "evidence-publication"
                buildCache { local { directory = settingsDir.resolve("verification-cache") } }
                """);
        write("build.gradle.kts", /* language=kotlin */ """
                plugins {
                    java
                    id("io.github.rahulsom.formal.tlaplus")
                }
                repositories { mavenCentral() }
                tlaplus {
                    repository()
                    exportStates.set(!providers.gradleProperty("disableExports").isPresent)
                }
                configurations.named("formalVerificationSupport") { dependencies.clear() }
                dependencies {
                    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
                    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
                }
                tasks.test {
                    useJUnitPlatform()
                    systemProperty("revision", providers.gradleProperty("revision").getOrElse("1"))
                    systemProperty("disabled", providers.gradleProperty("disableExports").isPresent)
                }
                """);
        write("src/test/java/EvidenceTest.java", /* language=JAVA */ """
                import java.nio.file.*;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                public class EvidenceTest {
                    @Test public void readsCurrentBatch() throws Exception {
                        String exported = System.getProperty("formal.tlaplus.exportDirectory");
                        if (Boolean.getBoolean("disabled")) {
                            assertNull(exported);
                            return;
                        }
                        assertNotNull(exported);
                        Path root = Path.of(exported);
                        for (String name : new String[]{"A", "Z"}) {
                            try (var paths = Files.walk(root)) {
                                Path dump = paths.filter(path -> path.getFileName().toString().equals(name + ".states.dump"))
                                    .findFirst().orElseThrow();
                                assertTrue(Files.readString(dump).contains("revision = " + System.getProperty("revision")));
                            }
                        }
                    }
                }
                """);
        importRevision(1, true);
        for (var name : List.of("A", "Z")) {
            write("src/main/tlaplus/" + name + ".tla", /* language=TLA+ */ """
                    ---- MODULE %s ----
                    EXTENDS Shared
                    VARIABLE revision
                    Init == revision = Revision
                    Next == UNCHANGED revision
                    Valid == %s
                    ====
                    """.formatted(
                            name, name.equals("A") ? "TRUE" : "Allowed"));
            write("src/main/tlaplus/" + name + ".cfg", "INIT Init\nNEXT Next\nINVARIANT Valid\n");
        }

        // Resolve JUnit without running TLC so the initial check and every replay share the offline cache key.
        runner(false, "test", "--dry-run").build();
        assertThat(runner("test").build().task(":test").getOutcome()).isEqualTo(SUCCESS);
        assertPublished(expected.get("unchanged"));
        assertThat(runner("clean", "test").build().task(":tlc").getOutcome()).isEqualTo(FROM_CACHE);
        assertPublished(expected.get("unchanged"));

        importRevision(2, true);
        var changed = runner("test", "-Prevision=2").build();
        assertThat(changed.task(":tlc").getOutcome()).isEqualTo(SUCCESS);
        assertThat(changed.task(":test").getOutcome()).isEqualTo(SUCCESS);
        assertPublished(expected.get("changed"));

        importRevision(3, false);
        var failed = runner("test", "-Prevision=3").buildAndFail();
        assertThat(failed.task(":test")).isNull();
        assertThat(project.resolve("build/reports/tlaplus/A.cfg/verification.log"))
                .exists();
        assertThat(project.resolve("build/reports/tlaplus/Z.cfg/verification.log"))
                .exists();
        assertPublished(expected.get("lateFailure"));

        importRevision(2, true);
        assertThat(runner("test", "-Prevision=2").build().task(":tlc").getOutcome())
                .isEqualTo(FROM_CACHE);
        assertPublished(expected.get("changed"));
        assertThat(runner("tlc", "test", "-PdisableExports")
                        .build()
                        .task(":test")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertPublished(expected.get("disabled"));
    }

    private void assertPublished(Map<String, String> state) throws IOException {
        var exports = project.resolve("build/formal/tlaplus");
        if (state.get("published").equals("0")) {
            assertThat(exports).doesNotExist();
        } else {
            try (var files = Files.walk(exports)) {
                var dumps = files.filter(path -> path.toString().endsWith(".states.dump"))
                        .toList();
                assertThat(dumps)
                        .hasSize(2)
                        .allSatisfy(dump ->
                                assertThat(Files.readString(dump)).contains("revision = " + state.get("consumed")));
            }
        }
    }

    private void importRevision(int revision, boolean allowed) throws IOException {
        write("src/main/tlaplus/Shared.tla", /* language=TLA+ */ """
                ---- MODULE Shared ----
                Revision == %d
                Allowed == %s
                ====
                """.formatted(revision, allowed ? "TRUE" : "FALSE"));
    }

    private void write(String relative, String content) throws IOException {
        var path = project.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    private GradleRunner runner(String... tasks) {
        return runner(true, tasks);
    }

    private GradleRunner runner(boolean offline, String... tasks) {
        var arguments = new ArrayList<>(List.of(tasks));
        arguments.addAll(List.of("--build-cache", "--configuration-cache", "--max-workers=2"));
        if (offline) arguments.add("--offline");
        return GradleRunner.create()
                .withProjectDir(project.toFile())
                .withPluginClasspath()
                .withTestKitDir(Path.of(System.getProperty("formalGradleTestKitHome"))
                        .resolve("shared")
                        .toFile())
                .withArguments(arguments);
    }
}
