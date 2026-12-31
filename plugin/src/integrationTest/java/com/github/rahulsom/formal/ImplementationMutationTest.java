package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.gradle.testkit.runner.GradleRunner;
import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImplementationMutationTest {
    @TempDir
    Path directory;

    @Test
    void conformanceTestsKillDeliberateProductionFaults() throws Exception {
        var checkout = Path.of(System.getProperty("formalGradleCheckoutDir"));
        for (var file : List.of(
                "settings.gradle.kts",
                "build.gradle.kts",
                "gradle/libs.versions.toml",
                ".editorconfig",
                "plugin/build.gradle.kts",
                "formal-verification-support/build.gradle.kts",
                "docs/build.gradle.kts",
                "config/spotless/xml.prefs")) copy(checkout, Path.of(file));
        for (var tree : List.of(
                "src/main/tlaplus",
                "plugin/src/main",
                "plugin/src/test",
                "plugin/src/integrationTest",
                "formal-verification-support/src/main")) {
            try (var files = Files.walk(checkout.resolve(tree))) {
                for (var file : files.filter(Files::isRegularFile).toList()) copy(checkout, checkout.relativize(file));
            }
        }
        var mutations = List.of(
                new Mutation(
                        "TlcScenario.java",
                        "return expectedViolation.isEmpty()",
                        "return true ? true : expectedViolation.isEmpty()",
                        "integrationTest",
                        "TlcOutcomeConformanceTest"),
                new Mutation(
                        "VerificationTask.java",
                        /* language=JAVA */ """
                        } else {
                                        failures++;
                                        getLogger().error("{} failed (exit {}). See {}", relative, status, log);\
                        """,
                        /* language=JAVA */ """
                        } else {
                                        failures = 0;
                                        getLogger().error("{} failed (exit {}). See {}", relative, status, log);\
                        """,
                        "integrationTest",
                        "BatchOutcomeConformanceTest"),
                new Mutation(
                        "AlloyVerifier.java", "var more = true;", "var more = false;", "test", "AlloyVerifierTest"));
        runner(
                        ":plugin:test",
                        "--tests",
                        "*.AlloyVerifierTest",
                        ":plugin:integrationTest",
                        "--tests",
                        "*.TlcOutcomeConformanceTest",
                        "--tests",
                        "*.BatchOutcomeConformanceTest")
                .build();
        for (var mutation : mutations) {
            var source = directory.resolve("plugin/src/main/java/com/github/rahulsom/formal/" + mutation.file());
            var original = Files.readString(source);
            assertThat(original.split(Pattern.quote(mutation.before()), -1).length - 1)
                    .isEqualTo(1);
            try {
                Files.writeString(source, original.replace(mutation.before(), mutation.after()));
                var result = runner(":plugin:" + mutation.suite(), "--tests", "*." + mutation.test())
                        .buildAndFail();
                assertThat(result.task(":plugin:compileJava"))
                        .as(result::getOutput)
                        .isNotNull();
                assertThat(result.task(":plugin:compileJava").getOutcome())
                        .as(result::getOutput)
                        .isEqualTo(TaskOutcome.SUCCESS);
                assertThat(result.task(":plugin:" + mutation.suite()))
                        .as(result::getOutput)
                        .isNotNull();
                assertThat(result.task(":plugin:" + mutation.suite()).getOutcome())
                        .as(result::getOutput)
                        .isEqualTo(TaskOutcome.FAILED);
                var xml = directory.resolve("plugin/build/test-results/" + mutation.suite()
                        + "/TEST-com.github.rahulsom.formal." + mutation.test() + ".xml");
                assertThat(Files.readString(xml))
                        .as("Mutation survived: " + mutation)
                        .contains("<failure");
            } finally {
                Files.writeString(source, original);
            }
        }
    }

    private void copy(Path checkout, Path relative) throws IOException {
        var destination = directory.resolve(relative);
        Files.createDirectories(destination.getParent());
        Files.copy(checkout.resolve(relative), destination);
    }

    private GradleRunner runner(String... arguments) {
        var options = new ArrayList<>(List.of(arguments));
        options.addAll(List.of("--console=plain", "--max-workers=2", "--no-watch-fs"));
        return GradleRunner.create()
                .withProjectDir(directory.toFile())
                .withTestKitDir(Path.of(System.getProperty("formalGradleTestKitHome"))
                        .resolve("shared")
                        .toFile())
                .withArguments(options);
    }

    private record Mutation(String file, String before, String after, String suite, String test) {}
}
