package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;
import org.gradle.work.DisableCachingByDefault;

/** Runs OpenJML static checking or compiles classes with runtime assertions using the managed OpenJML JDK. */
@DisableCachingByDefault(because = "The OpenJML solver and environment affect verification")
public abstract class OpenJmlTask extends DefaultTask {
    /** Selects static checking or runtime assertion compilation. */
    public enum Mode {
        /** Proves JML specifications statically. */
        ESC,
        /** Compiles Java classes with runtime assertion checks. */
        RAC
    }

    /** Creates a task that reruns verification on every invocation. */
    public OpenJmlTask() {
        getArguments().convention(List.of());
        getInferModulePath().convention(true);
        getProtectedRuntimePaths().convention(List.of());
        getOutputs().upToDateWhen(task -> false);
    }

    /** {@return the OpenJML checking mode} */
    @Input
    public abstract Property<Mode> getMode();

    /** {@return the Java files to check together, including generated sources and their task dependencies} */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSources();

    /** {@return roots containing separate JML specifications and Java helpers} */
    @InputFiles
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSpecificationPath();

    /** {@return the Java compile classpath} */
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    /** {@return whether modular sources infer module dependencies, following java.modularity.inferModulePath} */
    @Input
    public abstract Property<Boolean> getInferModulePath();

    /** {@return runtime inputs protected from RAC output cleanup without requiring their producer tasks} */
    @Input
    public abstract ListProperty<String> getProtectedRuntimePaths();

    /** {@return the installation supplied by provisionOpenjml} */
    @Internal
    public abstract DirectoryProperty getInstallationDirectory();

    /** {@return additional compiler options, following the checking mode and preceding source files} */
    @Input
    public abstract ListProperty<String> getArguments();

    /** {@return the working directory for resolving relative compiler options} */
    @Internal
    public abstract DirectoryProperty getWorkingDirectory();

    /** {@return the directory containing verification.log} */
    @OutputDirectory
    public abstract DirectoryProperty getReportDirectory();

    /** {@return the RAC output directory, absent for static checking} */
    @OutputDirectory
    @Optional
    public abstract DirectoryProperty getDestinationDirectory();

    /** {@return Gradle's process execution service} */
    @Inject
    protected abstract ExecOperations getExecOperations();

    /** {@return Gradle's file operations service} */
    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    /**
     * Checks all selected sources together and rejects nonzero verifier exit codes.
     * Failed RAC compilations remove partial classes so they cannot be executed later.
     * @throws IOException if reports or output directories cannot be written
     */
    @TaskAction
    public void verify() throws IOException {
        var reports = getReportDirectory().get().getAsFile().toPath();
        var inputs = new ArrayList<>(getSources().getFiles());
        inputs.addAll(getSpecificationPath().getFiles());
        inputs.addAll(getClasspath().getFiles());
        getProtectedRuntimePaths().get().stream().map(File::new).forEach(inputs::add);
        inputs.add(getInstallationDirectory().get().getAsFile());
        OpenJmlExecution.separate(reports, inputs);
        var destination = getDestinationDirectory().getOrNull();
        if (destination != null) {
            OpenJmlExecution.separate(destination.getAsFile().toPath(), inputs);
            OpenJmlExecution.separate(reports, List.of(destination.getAsFile()));
        }
        var command = new ArrayList<>(OpenJmlExecution.launcher(getInstallationDirectory(), "openjml"));
        command.add(getMode().get() == Mode.ESC ? "--esc" : "--rac");
        command.addAll(getArguments().get());
        // OpenJML parses its own flags before javac expands argument files.
        var compilerArguments = new ArrayList<String>();
        var modular = getInferModulePath().get()
                && getSources().getFiles().stream()
                        .anyMatch(source -> source.getName().equals("module-info.java"));
        var paths = OpenJmlModulePath.infer(
                modular,
                getClasspath().getFiles(),
                modular
                        ? OpenJmlModulePath.javaFeature(
                                getInstallationDirectory().get().getAsFile().toPath())
                        : 0);
        var compilerClasspath = paths.classpath();
        if (compilerClasspath.isEmpty()) {
            // javac treats an empty classpath string as the working directory.
            var emptyClasspath = reports.resolve("empty-classpath");
            getFileSystemOperations().delete(spec -> spec.delete(emptyClasspath));
            Files.createDirectories(emptyClasspath);
            compilerClasspath = List.of(emptyClasspath.toFile());
        }
        compilerArguments.addAll(List.of(
                "-cp",
                String.join(
                        File.pathSeparator,
                        compilerClasspath.stream().map(File::getAbsolutePath).toList())));
        if (!paths.modulePath().isEmpty())
            compilerArguments.addAll(List.of(
                    "--module-path",
                    String.join(
                            File.pathSeparator,
                            paths.modulePath().stream()
                                    .map(File::getAbsolutePath)
                                    .toList())));
        var roots = new ArrayList<>(getSpecificationPath().getFiles().stream()
                .filter(File::isDirectory)
                .map(File::getAbsolutePath)
                .toList());
        roots.addAll(paths.modulePath().stream().map(File::getAbsolutePath).toList());
        if (!roots.isEmpty()) {
            roots.add("$CP");
            command.addAll(List.of(
                    "--properties",
                    OpenJmlExecution.specificationProperties(reports, roots).toString()));
        }
        if (getMode().get() == Mode.RAC) {
            if (destination == null) throw new GradleException("RAC compilation requires destinationDirectory.");
            getFileSystemOperations().delete(spec -> spec.delete(destination));
            Files.createDirectories(destination.getAsFile().toPath());
            compilerArguments.addAll(List.of("-d", destination.getAsFile().getAbsolutePath()));
        }
        compilerArguments.addAll(getSources().getFiles().stream()
                .sorted()
                .map(File::getAbsolutePath)
                .toList());
        try {
            OpenJmlExecution.execute(
                    getExecOperations(),
                    command,
                    compilerArguments,
                    getWorkingDirectory().get().getAsFile().toPath(),
                    reports,
                    getLogger());
            if (getMode().get() == Mode.RAC && destination != null)
                Files.writeString(destination.getAsFile().toPath().resolve(OpenJmlExecution.RAC_RECEIPT), "");
        } catch (IOException | RuntimeException failure) {
            if (getMode().get() == Mode.RAC && destination != null)
                getFileSystemOperations().delete(spec -> spec.delete(destination));
            throw failure;
        }
    }
}
