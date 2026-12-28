package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.logging.Logger;
import org.gradle.process.ExecOperations;

final class OpenJmlExecution {
    static final String RAC_RECEIPT = ".formal-gradle-rac";

    private OpenJmlExecution() {}

    static List<String> launcher(DirectoryProperty installation, String script) {
        var windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows");
        var relative =
                script.equals("java") ? "jdk/bin/java" + (windows ? ".exe" : "") : script + (windows ? ".bat" : "");
        var executable = installation.get().getAsFile().toPath().resolve(relative);
        if (!Files.isRegularFile(executable))
            throw new GradleException("OpenJML launcher does not exist: " + executable);
        return List.of(executable.toString());
    }

    static void execute(
            ExecOperations operations, List<String> command, Path workingDirectory, Path reports, Logger logger)
            throws IOException {
        execute(
                operations,
                List.of(command.get(0)),
                command.subList(1, command.size()),
                workingDirectory,
                reports,
                logger);
    }

    static void execute(
            ExecOperations operations,
            List<String> command,
            List<String> arguments,
            Path workingDirectory,
            Path reports,
            Logger logger)
            throws IOException {
        Files.createDirectories(reports);
        var launch = new ArrayList<>(command);
        var argumentFile = reports.resolve("arguments.txt").toAbsolutePath();
        Files.writeString(
                argumentFile, arguments.stream().map(OpenJmlExecution::quote).collect(Collectors.joining("\n")));
        launch.add("@" + argumentFile);
        run(operations, launch, workingDirectory, reports, logger);
    }

    static Path classpathJar(Path reports, List<File> classpath) throws IOException {
        Files.createDirectories(reports);
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, OpenJmlRuntimeLauncher.class.getName());
        manifest.getMainAttributes()
                .put(
                        Attributes.Name.CLASS_PATH,
                        classpath.stream()
                                .map(file -> file.toURI().toASCIIString())
                                .collect(Collectors.joining(" ")));
        var jar = reports.resolve("runtime-classpath.jar").toAbsolutePath();
        var launcher = OpenJmlRuntimeLauncher.class.getName().replace('.', '/') + ".class";
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest);
                var input = OpenJmlRuntimeLauncher.class.getResourceAsStream("/" + launcher)) {
            if (input == null) throw new IOException("Missing OpenJML runtime launcher: " + launcher);
            output.putNextEntry(new JarEntry(launcher));
            input.transferTo(output);
            output.closeEntry();
        }
        return jar;
    }

    static Path specificationProperties(Path reports, List<String> roots) throws IOException {
        Files.createDirectories(reports);
        var path = reports.resolve("openjml.properties").toAbsolutePath();
        var properties = new Properties();
        properties.setProperty("org.openjml.option.specs-path", String.join(File.pathSeparator, roots));
        try (var output = Files.newOutputStream(path)) {
            properties.store(output, null);
        }
        return path;
    }

    static Path runtimeArguments(Path reports, String mainClass, List<String> arguments) throws IOException {
        return runtimeArguments(reports, "", mainClass, arguments);
    }

    static List<File> applicationModule(
            Path reports, String mainModule, File application, List<File> modulePath, List<File> resources)
            throws IOException {
        if (resources.isEmpty()) return modulePath;
        var modules = new ArrayList<>(modulePath);
        for (var index = 0; index < modules.size(); index++) {
            if (!canonical(modules.get(index)).equals(canonical(application))) continue;
            var jar = reports.resolve("runtime-application.jar").toAbsolutePath();
            var entries = new HashSet<String>();
            try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
                if (application.isDirectory()) {
                    addDirectory(output, entries, application.toPath());
                } else {
                    try (var input = new JarFile(application)) {
                        for (var entry : input.stream().toList()) {
                            if (!entries.add(entry.getName())) continue;
                            output.putNextEntry(new JarEntry(entry.getName()));
                            try (var content = input.getInputStream(entry)) {
                                content.transferTo(output);
                            }
                            output.closeEntry();
                        }
                    }
                }
                for (var resource : resources) addDirectory(output, entries, resource.toPath());
            }
            modules.set(index, jar.toFile());
            return modules;
        }
        throw new GradleException("Application module not found on the RAC module path: " + mainModule);
    }

    private static void addDirectory(JarOutputStream output, Set<String> entries, Path directory) throws IOException {
        var root = directory.toRealPath();
        try (var files = Files.walk(root, FileVisitOption.FOLLOW_LINKS)) {
            for (var file : files.filter(path -> !path.equals(root)).sorted().toList()) {
                var folder = Files.isDirectory(file);
                if (!folder && !Files.isRegularFile(file)) continue;
                var name = root.relativize(file).toString().replace('\\', '/') + (folder ? "/" : "");
                if (!entries.add(name)) continue;
                output.putNextEntry(new JarEntry(name));
                if (!folder) Files.copy(file, output);
                output.closeEntry();
            }
        }
    }

    static Path runtimeArguments(Path reports, String mainModule, String mainClass, List<String> arguments)
            throws IOException {
        Files.createDirectories(reports);
        var values = new ArrayList<>(List.of(mainModule, mainClass));
        values.addAll(arguments);
        var path = reports.resolve("runtime-arguments.txt").toAbsolutePath();
        Files.write(
                path,
                values.stream()
                        .map(value -> Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)))
                        .toList(),
                StandardCharsets.UTF_8);
        return path;
    }

    static Path stageModules(Path reports, List<File> modulePath) throws IOException {
        var directory = reports.resolve("runtime-modules").toAbsolutePath();
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            try (var files = Files.walk(directory)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        Files.createDirectories(directory);
        for (var index = 0; index < modulePath.size(); index++) {
            var entry = modulePath.get(index);
            var target = directory.resolve("module-" + index + ".jar");
            if (entry.isDirectory()) {
                try (var output = new JarOutputStream(Files.newOutputStream(target))) {
                    addDirectory(output, new HashSet<>(), entry.toPath());
                }
            } else {
                Files.copy(entry.toPath(), target);
            }
        }
        return directory;
    }

    static String relative(Path workingDirectory, Path file) {
        try {
            return workingDirectory
                    .toAbsolutePath()
                    .relativize(file.toAbsolutePath())
                    .toString();
        } catch (IllegalArgumentException differentRoots) {
            return file.toAbsolutePath().toString();
        }
    }

    static void run(ExecOperations operations, List<String> command, Path workingDirectory, Path reports, Logger logger)
            throws IOException {
        Files.createDirectories(reports);
        var log = reports.resolve("verification.log");
        int status;
        try {
            status = VerifierProcess.execute(
                    operations,
                    command,
                    workingDirectory,
                    log,
                    null,
                    List.of("SMT_SOLVER_DIR", "OPENJML_SPECS", "OPENJML_INSTALL"));
        } catch (GradleException failure) {
            throw new GradleException("Could not launch managed OpenJML. See " + log, failure);
        }
        if (status != 0) {
            logger.error(Files.readString(log));
            throw new GradleException("OpenJML failed (exit " + status + "). See " + log);
        }
        logger.lifecycle("OpenJML output is in {}", log);
    }

    private static String quote(String argument) {
        return "\""
                + argument.replace("\\", "\\\\")
                        .replace("\"", "\\\"")
                        .replace("\n", "\\n")
                        .replace("\r", "\\r")
                        .replace("\t", "\\t")
                        .replace("\f", "\\f")
                + "\"";
    }

    static Path canonical(File file) {
        try {
            return file.getCanonicalFile().toPath();
        } catch (IOException failure) {
            throw new GradleException("Could not resolve OpenJML input path: " + file, failure);
        }
    }

    static boolean ownedRacOutput(Path directory) {
        if (!Files.exists(directory)) return true;
        if (!Files.isDirectory(directory)) return false;
        if (Files.isRegularFile(directory.resolve(RAC_RECEIPT))) return true;
        try (var files = Files.list(directory)) {
            return files.findAny().isEmpty();
        } catch (IOException failure) {
            throw new GradleException("Could not inspect RAC output directory: " + directory, failure);
        }
    }

    static void separate(Path output, Iterable<File> inputs) throws IOException {
        if (Files.isSymbolicLink(output))
            throw new GradleException("OpenJML output directory must not be a symbolic link: " + output);
        var canonical = output.toFile().getCanonicalFile().toPath();
        for (var input : inputs) {
            var path = input.getCanonicalFile().toPath();
            if (canonical.startsWith(path) || passesThroughDirectory(input.toPath(), canonical)) {
                throw new GradleException("OpenJML output directories must not overlap inputs or each other: " + output
                        + " and " + input);
            }
        }
    }

    private static boolean passesThroughDirectory(Path path, Path directory) throws IOException {
        // Cleanup can remove an ancestor symlink even when the final input resolves outside the output.
        for (var current = path.toAbsolutePath(); current != null; current = current.getParent()) {
            if (current.toFile().getCanonicalFile().toPath().startsWith(directory)) return true;
        }
        return false;
    }
}
