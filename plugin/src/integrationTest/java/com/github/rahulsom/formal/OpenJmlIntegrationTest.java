package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.gradle.testkit.runner.TaskOutcome.NO_SOURCE;
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.ToolProvider;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Execution(ExecutionMode.CONCURRENT)
class OpenJmlIntegrationTest {
    @TempDir
    static Path toolProject;

    private static Path compilerInstallation;

    @TempDir
    Path project;

    @ParameterizedTest
    @ValueSource(strings = {"environment", "workingDirectory", "staleEmptyDirectory"})
    void ignoresAmbientCompilerClasspath(String location) throws IOException {
        consumer();
        useCompilerFixture();
        var dependency = write("ambient-src/External.java", "public class External {}\n");
        var classes = switch (location) {
            case "workingDirectory" -> project;
            case "staleEmptyDirectory" ->
                Files.createDirectories(project.resolve("build/reports/openjmlCheck/empty-classpath"));
            default -> Files.createDirectories(project.resolve("ambient-classes"));
        };
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", classes.toString(), dependency.toString()))
                .isZero();
        write("src/main/java/Counter.java", "public class Counter { public External external; }\n");
        var environment = new HashMap<>(System.getenv());
        environment.put("CLASSPATH", classes.toString());
        assertThat(compilerRunner("openjmlCheck")
                        .withEnvironment(environment)
                        .buildAndFail()
                        .getOutput())
                .contains("cannot find symbol", "External");
    }

    @Test
    void emptySourcesNeedNoDownloadAndReuseConfigurationCache() throws IOException {
        consumer();
        var first = runner("openjmlCheck", "openjmlRacRun", "--offline").build();
        assertThat(first.task(":provisionOpenjml").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(first.task(":openjmlCheck").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(first.task(":openjmlRacCompile").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(first.task(":openjmlRacRun").getOutcome()).isEqualTo(NO_SOURCE);
        assertThat(runner("openjmlCheck", "openjmlRacRun", "--offline").build().getOutput())
                .contains("Reusing configuration cache.");
        assertThat(project.resolve("build/tools/openjml")).doesNotExist();
    }

    @Test
    void infersModulePathForStaticCheckingAndRacCompilation() throws IOException {
        consumer();
        useCompilerFixture();
        var descriptor = write(
                "library-src/module-info.java",
                "module library { exports library; provides library.Service with library.Library; }\n");
        var service = write(
                "library-src/library/Service.java", "package library; public interface Service { int value(); }\n");
        var library = write(
                "library-src/library/Library.java",
                "package library; public class Library implements Service { public int value() { return 1; } }\n");
        var entry = write(
                "library-src/library/Entry.java",
                "package library; public class Entry extends internal.EntryBase {}\n");
        var entryBase = write("library-src/internal/EntryBase.java", /* language=JAVA */ """
                package internal;
                public class EntryBase {
                    public static void main(String[] args) {
                        System.out.println("cross-module-main");
                    }
                }
                """);
        var classes = Files.createDirectories(project.resolve("library-classes"));
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "--release",
                                "17",
                                "-d",
                                classes.toString(),
                                descriptor.toString(),
                                service.toString(),
                                library.toString(),
                                entry.toString(),
                                entryBase.toString()))
                .isZero();
        try (var jar = new JarOutputStream(Files.newOutputStream(project.resolve("library.jar")));
                var paths = Files.walk(classes)) {
            for (var file : paths.filter(Files::isRegularFile).toList()) {
                jar.putNextEntry(
                        new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, jar);
                jar.closeEntry();
            }
        }
        for (var index = 0; index < 100; index++) {
            var manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Automatic-Module-Name", "extra.module" + index);
            var jar = project.resolve(
                    "extra-modules/dependency-with-a-long-name-to-exercise-specification-path-files-" + index + ".jar");
            Files.createDirectories(jar.getParent());
            try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {}
        }
        append(/* language=kotlin */ """
                apply(plugin = "application")
                configure<JavaApplication> {
                    mainModule.set("application")
                    mainClass.set(if (providers.gradleProperty("crossModuleMain").isPresent) "example.DependencyMain" else "example.Main")
                    applicationDefaultJvmArgs = listOf("--add-opens=java.base/java.lang=application")
                }
                dependencies { implementation(files("library.jar")); implementation(fileTree("extra-modules")) }
                tasks.named<com.github.rahulsom.formal.OpenJmlTask>("openjmlCheck") { arguments.add("--method=proven") }
                val generateResources = tasks.register<Copy>("generateResources") {
                    from("extra-resources")
                    into(layout.buildDirectory.dir("generated/resources"))
                }
                sourceSets.main { output.dir(generateResources) }
                """);
        write("src/main/resources/message.txt", "module-resource");
        write("src/main/resources/assets/message.txt", "nested-module-resource");
        write("src/main/java/example/DependencyMain.java", /* language=JAVA */ """
                package example;
                public class DependencyMain extends library.Entry {}
                """);
        write("extra-resources/generated.txt", "generated-module-resource");
        write(
                "src/main/java/module-info.java",
                "module application { requires library; requires jdk.incubator.vector; uses library.Service; }\n");
        write("src/main/java/example/Main.java", /* language=JAVA */ """
                package example;
                public class Main extends hidden.Base {
                    static { initialized = true; }
                    //@ ensures \\result == 1;
                    public static int proven() { return 1; }
                }
                """);
        write("src/main/java/hidden/Base.java", /* language=JAVA */ """
                package hidden;
                import example.Main;
                import library.Service;
                import java.util.ServiceLoader;
                public class Base {
                    protected static boolean initialized;
                    public static void main(String[] args) throws Exception {
                        if (!initialized) throw new IllegalStateException("Entry class not initialized");
                        if (!Main.class.getModule().isNamed()) throw new AssertionError("Application is not modular");
                        if (Main.class.getModule().getLayer() != ModuleLayer.boot()) throw new IllegalStateException("Application is not in the boot layer");
                        String.class.getDeclaredField("value").setAccessible(true);
                        if (Main.class.getResourceAsStream("/message.txt") == null) throw new AssertionError("Missing module resource");
                        if (Main.class.getResourceAsStream("/generated.txt") == null) throw new AssertionError("Missing generated module resource");
                        if (Main.class.getResource("/assets/") == null) throw new AssertionError("Missing module resource directory");
                        System.out.println("module-service-" + ServiceLoader.load(Service.class).iterator().next().value());
                    }
                }
                """);
        var first = compilerRunner("openjmlCheck", "openjmlRacCompile").build();
        assertThat(first.task(":openjmlCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(first.task(":openjmlRacCompile").getOutcome()).isEqualTo(SUCCESS);
        assertThat(project.resolve("build/openjml/rac/module-info.class")).exists();
        var run = compilerRunner("openjmlRacRun");
        assertThat(run.build().task(":openjmlRacRun").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(project.resolve("build/reports/openjmlRacRun/verification.log")))
                .contains("module-service-1");
        assertThat(run.build().getOutput()).contains("Reusing configuration cache.");
        assertThat(compilerRunner("openjmlRacRun", "-PcrossModuleMain").build().getOutput())
                .contains("BUILD SUCCESSFUL");
        assertThat(Files.readString(project.resolve("build/reports/openjmlRacRun/verification.log")))
                .contains("cross-module-main");
        var reused = compilerRunner("openjmlCheck", "openjmlRacCompile").build();
        assertThat(reused.task(":openjmlCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(reused.getOutput()).contains("Reusing configuration cache.");
        append("java.modularity.inferModulePath.set(false)\n");
        assertThat(compilerRunner("openjmlCheck").buildAndFail().getOutput()).contains("module not found: library");
    }

    @Test
    void verifiesTheTutorialContractAndReportsAFailedPostcondition() throws IOException {
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "openjml-tutorial"
            """);
        try (var build = getClass().getResourceAsStream("/examples/tutorial-openjml.gradle.kts")) {
            write(
                    "build.gradle.kts",
                    new String(Objects.requireNonNull(build).readAllBytes(), StandardCharsets.UTF_8)
                            .replace(" version \"VERSION\"", ""));
        }
        useCompilerFixture();
        String contract;
        try (var source = getClass().getResourceAsStream("/verifiers/jml/Counter.java")) {
            contract = new String(Objects.requireNonNull(source).readAllBytes(), StandardCharsets.UTF_8);
        }
        var counter = write("src/main/java/Counter.java", contract);

        assertThat(compilerRunner("openjmlCheck").build().task(":openjmlCheck").getOutcome())
                .isEqualTo(SUCCESS);
        Files.writeString(counter, contract.replace("return n + 1;", "return n;"));
        compilerRunner("openjmlCheck").buildAndFail();
        assertThat(project.resolve("build/reports/openjmlCheck/verification.log"))
                .content()
                .contains("Postcondition");

        Files.writeString(counter, contract);
        assertThat(compilerRunner("check").build().task(":openjmlCheck").getOutcome())
                .isEqualTo(SUCCESS);
    }

    @Test
    void provisionsRealJdkChecksContractsAndRunsInstrumentedApplicationOffline() throws IOException {
        consumer();
        try (var example = getClass().getResourceAsStream("/examples/openjml.gradle.kts")) {
            var text = new String(Objects.requireNonNull(example).readAllBytes(), StandardCharsets.UTF_8);
            var imports = text.substring(0, text.indexOf("// tag::"));
            var build = project.resolve("build.gradle.kts");
            Files.writeString(build, imports + Files.readString(build) + text.substring(imports.length()));
        }
        append(/* language=kotlin */ """
                apply(plugin = "application")
                configure<JavaApplication> {
                    mainClass.set("Counter")
                    applicationDefaultJvmArgs = listOf("-Dexample=application-option")
                }
                dependencies { implementation(files("dependency classes")) }
                if (providers.gradleProperty("unavailableRuntime").isPresent) {
                    dependencies { runtimeOnly("missing:runtime:0") }
                    val customRuntime = configurations.create("customRuntime")
                    dependencies.add(customRuntime.name, "missing:runner:0")
                    tasks.named<OpenJmlRunTask>("openjmlRacRun") {
                        classpath.from(Callable { listOf(customRuntime) })
                        resourceDirectories.from(Callable { listOf(customRuntime) })
                    }
                }
                if (providers.gradleProperty("racOnlyInputs").isPresent) {
                    val racOnly = configurations.create("racOnly")
                    dependencies.add(racOnly.name, "missing:rac:0")
                    val racSources = tasks.register("generateRacOnlySources") {
                        outputs.dir(layout.buildDirectory.dir("rac-only"))
                        doLast { error("RAC-only producer ran during ESC") }
                    }
                    tasks.named<OpenJmlTask>("openjmlRacCompile") {
                        sources.setFrom(files(racSources).asFileTree.matching { include("**/*.java") })
                        classpath.from(Callable { listOf(racOnly) })
                    }
                }
                tasks.named<OpenJmlTask>("openjmlCheck") { arguments.addAll("--method=increment", "-J-Xmx512m") }
                tasks.named<OpenJmlRunTask>("openjmlRacRun") { arguments.add("é日本語".repeat(3000)) }
                val generateContracts = tasks.register<Copy>("generateContracts") {
                    from("templates")
                    into(layout.buildDirectory.dir("generated/contracts"))
                }
                sourceSets.main { java.srcDir(generateContracts) }
                val generateResources = tasks.register<Copy>("generateResources") {
                    from("extra-resources")
                    into(layout.buildDirectory.dir("generated/resources"))
                }
                sourceSets.main { output.dir(generateResources) }
                """);
        write("templates/Generated.java", "public class Generated {}\n");
        for (var index = 0; index < 80; index++) {
            var name = "Generated" + index + "WithALongNameToExerciseCompilerArgumentFiles";
            write("templates/" + name + ".java", "public class " + name + " {}\n");
        }
        write("src/main/resources/message.txt", "application-resource");
        write("extra-resources/generated.txt", "generated-resource");
        var dependency = write("Dependency.java", /* language=JAVA */ """
                package library;
                import java.nio.charset.StandardCharsets;
                public class Dependency {
                    public static int increment(int n) { return n + 1; }
                    public static void show(String[] args) throws Exception {
                        if (System.getenv("FORMAL_OPENJML_GITHUB_TOKEN") != null) throw new AssertionError("Download credentials reached application");
                        for (var name : new String[] {"SMT_SOLVER_DIR", "OPENJML_SPECS", "OPENJML_INSTALL"}) {
                            if ("stale-openjml-installation".equals(System.getenv(name))) throw new AssertionError("Stale installation reached application: " + name);
                        }
                        System.out.println(args[0]);
                        if (args.length > 1) {
                            if (!args[1].equals("é日本語".repeat(3000))) throw new AssertionError("Application argument changed");
                            System.out.println("long-unicode-argument");
                        }
                        System.out.println(System.getProperty("example"));
                        System.out.println(42);
                        try (var resource = Dependency.class.getResourceAsStream("/message.txt")) {
                            System.out.println(new String(resource.readAllBytes(), StandardCharsets.UTF_8));
                        }
                        try (var resource = Dependency.class.getResourceAsStream("/generated.txt")) {
                            System.out.println(new String(resource.readAllBytes(), StandardCharsets.UTF_8));
                        }
                        if (args[0].equals("exit")) System.exit(7);
                    }
                }
                """);
        var classes = Files.createDirectories(project.resolve("dependency classes"));
        assertThat(ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "--release",
                                "17",
                                "-encoding",
                                "UTF-8",
                                "-d",
                                classes.toString(),
                                dependency.toString()))
                .isZero();
        write("dependency classes/library/Dependency.jml", /* language=JAVA */ """
                package library;
                public class Dependency {
                    //@ requires n >= 0 && n < Integer.MAX_VALUE;
                    //@ ensures \\result == n + 1;
                    //@ assignable \\nothing;
                    public static int increment(int n);
                    public static void show(String[] args) throws Exception;
                }
                """);
        var source = write("src/main/java/Counter.java", /* language=JAVA */ """
                import library.Dependency;
                public class Counter {
                    public static int increment(int n) { return Dependency.increment(n); }
                    public static void main(String[] args) throws Exception {
                        Dependency.show(args);
                        System.out.println(increment(1));
                    }
                }
                """);
        var specification = write("src/main/java/Counter.jml", /* language=JAVA */ """
                public class Counter {
                    //@ requires n >= 0 && n < Integer.MAX_VALUE;
                    //@ ensures \\result == n + 1;
                    public static int increment(int n);
                }
                """);
        var first = runner("check").build();
        assertThat(first.task(":provisionOpenjml").getOutcome()).isEqualTo(SUCCESS);
        assertThat(first.task(":generateContracts").getOutcome()).isEqualTo(SUCCESS);
        assertThat(first.task(":openjmlCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(first.task(":openjmlRacCompile")).isNull();
        var installation = project.resolve("build/tools/openjml");
        assertThat(installation.resolve("jmlruntime.jar")).exists();
        var firstReceipt = Files.getLastModifiedTime(installation.resolve(".verified-sha256"));
        var offline = runner("check", "--offline").build();
        assertThat(offline.task(":openjmlCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.getLastModifiedTime(installation.resolve(".verified-sha256")))
                .isEqualTo(firstReceipt);
        assertThat(runner("check", "--offline").build().getOutput()).contains("Reusing configuration cache.");
        assertThat(runner("openjmlCheck", "--offline", "-PunavailableRuntime")
                        .build()
                        .task(":openjmlCheck")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        assertThat(runner("openjmlCheck", "--offline", "-PunavailableRuntime")
                        .build()
                        .getOutput())
                .contains("Reusing configuration cache.");
        var distinctInputs =
                runner("openjmlCheck", "--offline", "-PracOnlyInputs").build();
        assertThat(distinctInputs.task(":openjmlCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(distinctInputs.task(":generateRacOnlySources")).isNull();
        assertThat(runner("openjmlCheck", "--offline", "-PracOnlyInputs")
                        .build()
                        .getOutput())
                .contains("Reusing configuration cache.");
        var restored = runner("clean", "openjmlCheck", "--offline").build();
        assertThat(restored.task(":openjmlCheck").getOutcome()).isEqualTo(SUCCESS);
        assertThat(restored.getOutput()).contains("Installing OpenJML").doesNotContain("Downloading OpenJML");
        var environment = new HashMap<>(System.getenv());
        environment.put("FORMAL_OPENJML_GITHUB_TOKEN", "fixture-token");
        for (var name : List.of("SMT_SOLVER_DIR", "OPENJML_SPECS", "OPENJML_INSTALL")) {
            environment.put(name, "stale-openjml-installation");
        }
        assertThat(runner("openjmlCheck", "--offline")
                        .withEnvironment(environment)
                        .build()
                        .task(":openjmlCheck")
                        .getOutcome())
                .isEqualTo(SUCCESS);
        var run = runner("openjmlRacRun", "--offline")
                .withEnvironment(environment)
                .build();
        assertThat(run.task(":openjmlRacCompile").getOutcome()).isEqualTo(SUCCESS);
        assertThat(run.task(":openjmlRacRun").getOutcome()).isEqualTo(SUCCESS);
        assertThat(run.task(":compileJava")).isNull();
        assertThat(run.task(":generateResources").getOutcome()).isEqualTo(SUCCESS);
        assertThat(project.resolve("build/openjml/rac/Generated.class")).exists();
        var runtimeLog = project.resolve("build/reports/openjmlRacRun/verification.log");
        assertThat(Files.readString(runtimeLog))
                .contains(
                        "hello world",
                        "long-unicode-argument",
                        "application-option",
                        "42",
                        "application-resource",
                        "generated-resource",
                        "2");
        assertThat(runner("openjmlRacRun", "--offline").build().getOutput()).contains("Reusing configuration cache.");
        Files.writeString(specification, Files.readString(specification).replace("n + 1", "n + 2"));
        var violated = runner("openjmlCheck", "openjmlRacRun", "--offline", "--continue")
                .buildAndFail();
        assertThat(violated.getOutput()).contains("OpenJML failed (exit 6)", "Postcondition", "verification.log");
        assertThat(violated.task(":openjmlRacRun").getOutcome()).isEqualTo(SUCCESS);
        assertThat(Files.readString(runtimeLog)).contains("JML postcondition is false");
        Files.writeString(specification, Files.readString(specification).replace("n + 2", "n + 1"));
        append(/* language=kotlin */ """
            tasks.named<OpenJmlRunTask>("openjmlRacRun") { arguments.set(listOf("exit")) }
            """);
        assertThat(runner("openjmlRacRun", "--offline").buildAndFail().getOutput())
                .contains("OpenJML failed (exit 7)");
        Files.writeString(source, "not Java");
        assertThat(runner("openjmlRacCompile", "--offline").buildAndFail().getOutput())
                .contains("OpenJML failed");
        assertThat(project.resolve("build/openjml/rac/Counter.class")).doesNotExist();
        append("openjml { toolSha256.set(\"" + "00".repeat(32) + "\") }\n");
        assertThat(runner("openjmlCheck", "--offline").buildAndFail().getOutput())
                .contains("SHA-256 mismatch");
    }

    private void consumer() throws IOException {
        write("settings.gradle.kts", /* language=kotlin */ """
            rootProject.name = "openjml-consumer"
            """);
        write("build.gradle.kts", /* language=kotlin */ """
                    import java.util.concurrent.Callable
                    plugins { id("io.github.rahulsom.formal.openjml") }
                    """);
    }

    private void useCompilerFixture() throws IOException {
        append(/* language=kotlin */ """
                tasks.named<com.github.rahulsom.formal.OpenJmlProvisionTask>("provisionOpenjml") {
                    installationDirectory.fileValue(file(providers.gradleProperty("compilerFixture").get()))
                }
                """);
    }

    // The compiler cases use one real installation. The provisioning cases exercise their own installations.
    private static synchronized Path compilerInstallation() throws IOException {
        if (compilerInstallation == null) {
            Files.writeString(toolProject.resolve("settings.gradle.kts"), /* language=kotlin */ """
                rootProject.name = "openjml-fixture"
                """);
            Files.writeString(toolProject.resolve("build.gradle.kts"), /* language=kotlin */ """
                        plugins { id("io.github.rahulsom.formal.openjml") }
                        """);
            var source = toolProject.resolve("src/main/java/Fixture.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, "class Fixture {}\n");
            var result = runnerFor(toolProject, List.of("provisionOpenjml")).build();
            assertThat(result.task(":provisionOpenjml").getOutcome()).isEqualTo(SUCCESS);
            compilerInstallation = toolProject.resolve("build/tools/openjml");
        }
        return compilerInstallation;
    }

    private void append(String text) throws IOException {
        Files.writeString(project.resolve("build.gradle.kts"), text, StandardOpenOption.APPEND);
    }

    private Path write(String path, String text) throws IOException {
        var file = project.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private GradleRunner runner(String... tasks) {
        return runnerFor(project, List.of(tasks));
    }

    private GradleRunner compilerRunner(String... tasks) throws IOException {
        var arguments = new ArrayList<>(List.of(tasks));
        arguments.addAll(List.of("--offline", "-x", "provisionOpenjml", "-PcompilerFixture=" + compilerInstallation()));
        return runnerFor(project, arguments);
    }

    private static GradleRunner runnerFor(Path directory, List<String> tasks) {
        var arguments = new ArrayList<>(tasks);
        arguments.addAll(List.of("--stacktrace", "--configuration-cache", "--max-workers=2"));
        return GradleRunner.create()
                .withProjectDir(directory.toFile())
                .withPluginClasspath()
                .withTestKitDir(
                        Path.of(System.getProperty("formalGradleTestKitHome")).toFile())
                .withArguments(arguments);
    }
}
