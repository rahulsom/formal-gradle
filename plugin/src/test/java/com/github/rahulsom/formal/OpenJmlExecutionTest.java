package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.jar.JarFile;
import javax.tools.ToolProvider;
import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpenJmlExecutionTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesResourceDirectoriesDuringModuleStaging(boolean stageDirectory) throws Exception {
        var resources = Files.createDirectories(directory.resolve("resources"));
        Files.createDirectories(resources.resolve("assets/empty"));
        Files.writeString(resources.resolve("assets/message.txt"), "resource");
        assertResourceDirectories(stagedResources(resources, stageDirectory));
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @CsvSource({"root,false", "root,true", "nested,false", "nested,true"})
    void stagesSymbolicDirectoryInputs(String link, boolean stageDirectory) throws Exception {
        var external = Files.createDirectories(directory.resolve("external"));
        Files.createDirectories(external.resolve("assets/empty"));
        Files.writeString(external.resolve("assets/message.txt"), "resource");
        var resources = link.equals("root")
                ? Files.createSymbolicLink(directory.resolve("resources"), external)
                : Files.createDirectories(directory.resolve("resources"));
        if (link.equals("nested")) Files.createSymbolicLink(resources.resolve("assets"), external.resolve("assets"));
        assertResourceDirectories(stagedResources(resources, stageDirectory));
    }

    @ParameterizedTest
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @ValueSource(strings = {"source", "directory"})
    void preservesInputAccessThroughLinksInsideCleanup(String input) throws Exception {
        var external = Files.createDirectories(directory.resolve("external"));
        Files.writeString(external.resolve("Counter.java"), "class Counter {}");
        var output = Files.createDirectories(directory.resolve("output"));
        var link = Files.createSymbolicLink(output.resolve("sources"), external);
        var path = input.equals("source") ? link.resolve("Counter.java") : link;
        assertThatThrownBy(() -> OpenJmlExecution.separate(output, List.of(path.toFile())))
                .isInstanceOf(GradleException.class)
                .hasMessageContaining("overlap");
        assertThat(link).isSymbolicLink();
        assertThat(link.resolve("Counter.java")).hasContent("class Counter {}");
    }

    private Path stagedResources(Path resources, boolean stageDirectory) throws Exception {
        var reports = Files.createDirectories(directory.resolve("reports"));
        var application = Files.createDirectories(directory.resolve("application"));
        return stageDirectory
                ? OpenJmlExecution.stageModules(reports, List.of(resources.toFile()))
                        .resolve("module-0.jar")
                : OpenJmlExecution.applicationModule(
                                reports,
                                "application",
                                application.toFile(),
                                List.of(application.toFile()),
                                List.of(resources.toFile()))
                        .get(0)
                        .toPath();
    }

    private static void assertResourceDirectories(Path jar) throws Exception {
        try (var entries = new JarFile(jar.toFile())) {
            assertThat(entries.getJarEntry("assets/")).isNotNull();
            assertThat(entries.getJarEntry("assets/empty/")).isNotNull();
            assertThat(entries.getJarEntry("assets/message.txt")).isNotNull();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesLongAndQuotedArguments(boolean nativeRuntime) throws Exception {
        var classes =
                Files.createDirectories(directory.resolve(nativeRuntime ? "classes café 日本語" : "classes with spaces"));
        var source = directory.resolve("Echo.java");
        Files.writeString(source, /* language=JAVA */ """
                import java.nio.charset.StandardCharsets;
                import java.util.Base64;
                public class Echo {
                    public static void main(String[] args) {
                        System.out.println(Base64.getEncoder().encodeToString(System.getProperty("message").getBytes(StandardCharsets.UTF_8)));
                        for (var arg : args) {
                            System.out.println(Base64.getEncoder().encodeToString(arg.getBytes(StandardCharsets.UTF_8)));
                        }
                    }
                }
                """);
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "--release", "17", "-d", classes.toString(), source.toString()))
                .isZero();
        var arguments = new ArrayList<>(List.of(
                "",
                "a b",
                "a\"b'c",
                "C:\\directory with spaces\\",
                "#comment",
                "@literal",
                "a\nb\rc\td\fe",
                "x".repeat(12000)));
        if (nativeRuntime) arguments.add("café日本語");
        var message = "hello world";
        var reports = directory.resolve("reports with spaces");
        var classpath = new ArrayList<>(List.of(classes.toFile()));
        if (nativeRuntime) {
            for (var index = 0; index < 100; index++) {
                classpath.add(Files.createDirectories(directory.resolve("extra classpath entry with spaces " + index))
                        .toFile());
            }
        }
        var command = new ArrayList<>(
                List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Dmessage=" + message));
        if (nativeRuntime) {
            command.addAll(List.of(
                    "-jar",
                    OpenJmlExecution.relative(directory, OpenJmlExecution.classpathJar(reports, classpath)),
                    OpenJmlExecution.relative(
                            directory, OpenJmlExecution.runtimeArguments(reports, "Echo", arguments))));
        } else {
            command.addAll(List.of("-cp", classes.toString(), "Echo"));
            command.addAll(arguments);
        }
        var task = ProjectBuilder.builder()
                .withProjectDir(directory.toFile())
                .build()
                .getTasks()
                .create("run", OpenJmlRunTask.class);
        if (nativeRuntime) {
            OpenJmlExecution.run(task.getExecOperations(), command, directory, reports, task.getLogger());
        } else {
            OpenJmlExecution.execute(task.getExecOperations(), command, directory, reports, task.getLogger());
        }
        var expected = new ArrayList<String>();
        expected.add(Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8)));
        arguments.stream()
                .map(value -> Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)))
                .forEach(expected::add);
        assertThat(Files.readAllLines(reports.resolve("verification.log"))).containsExactlyElementsOf(expected);
        assertThat(reports.resolve(nativeRuntime ? "runtime-classpath.jar" : "arguments.txt"))
                .exists();
    }
}
