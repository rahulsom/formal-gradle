package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VerifierProcessTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(ints = {1000, 3000})
    void forwardsBoundedWarningPrefixesAndRetainsCompleteLogs(int length) throws Exception {
        var source = Files.writeString(directory.resolve("Warnings.java"), /* language=JAVA */ """
                import java.nio.charset.StandardCharsets;
                public class Warnings {
                    public static void main(String[] args) {
                        System.out.writeBytes(("Alloy migration: " + "\u00e9".repeat(Integer.parseInt(args[0])) + "\\nnext\\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-encoding", "UTF-8", source.toString()))
                .isZero();
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .register("run", VerificationTask.class)
                .get();
        var lines = new ArrayList<String>();
        var log = directory.resolve("verification.log");
        var command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                directory.toString(),
                "Warnings",
                Integer.toString(length));
        assertThat(VerifierProcess.execute(
                        task.getExecOperations(),
                        command,
                        directory,
                        log,
                        lines::add,
                        List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")))
                .isZero();
        var warning = AlloyVerifier.MIGRATION_WARNING + "\u00e9".repeat(length);
        assertThat(log).content(StandardCharsets.UTF_8).isEqualTo(warning + "\nnext\n");
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).startsWith(AlloyVerifier.MIGRATION_WARNING);
        assertThat(lines.get(0).getBytes(StandardCharsets.UTF_8).length).isLessThan(2150);
        if (length > 1000) {
            var marker = " [truncated; see verification log]";
            assertThat(lines.get(0)).endsWith(marker);
            assertThat(warning)
                    .startsWith(lines.get(0).substring(0, lines.get(0).length() - marker.length()));
        } else assertThat(lines.get(0)).isEqualTo(warning);
        assertThat(lines.get(1)).isEqualTo("next");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void filtersEnvironmentUsingPlatformCaseRules(boolean windows) {
        var environment = new HashMap<String, Object>(Map.of(
                "FORMAL_OPENJML_GITHUB_TOKEN",
                "secret",
                "Formal_OpenJml_GitHub_Token",
                "alias",
                "OPENJML_INSTALL",
                "stale",
                "OpenJml_Install",
                "alias",
                "PATH",
                "retained"));
        VerifierProcess.filterEnvironment(environment, List.of("OPENJML_INSTALL"), windows);
        assertThat(environment).doesNotContainKeys("FORMAL_OPENJML_GITHUB_TOKEN", "OPENJML_INSTALL");
        assertThat(environment.containsKey("Formal_OpenJml_GitHub_Token")).isEqualTo(!windows);
        assertThat(environment.containsKey("OpenJml_Install")).isEqualTo(!windows);
        assertThat(environment).containsEntry("PATH", "retained");
    }
}
