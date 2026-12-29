package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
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

/** Runs RAC-instrumented application classes using the OpenJML runtime. */
@DisableCachingByDefault(because = "Application execution can have side effects and depends on the environment")
public abstract class OpenJmlRunTask extends DefaultTask {
    /** Creates an application runner that executes on every invocation. */
    public OpenJmlRunTask() {
        getArguments().convention(List.of());
        getJvmArguments().convention(List.of());
        getOutputs().upToDateWhen(task -> false);
    }

    /** {@return sources controlling whether RAC execution has any application to run} */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSources();

    /** {@return the instrumented classes followed by runtime dependencies and resources} */
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    /** {@return application resource directories, included inside the named application module when modular} */
    @InputFiles
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getResourceDirectories();

    /** {@return the RAC compiler's classes directory, used to assemble application module resources} */
    @Internal
    public abstract DirectoryProperty getApplicationClassesDirectory();

    /** {@return the managed OpenJML installation containing its JDK and runtime library} */
    @Internal
    public abstract DirectoryProperty getInstallationDirectory();

    /** {@return the shared archive cache protected from report and module staging cleanup} */
    @Internal
    public abstract DirectoryProperty getArchiveDirectory();

    /** {@return the application's main class, conventionally application.mainClass} */
    @Input
    @Optional
    public abstract Property<String> getMainClass();

    /** {@return the application's named module, conventionally application.mainModule} */
    @Input
    @Optional
    public abstract Property<String> getMainModule();

    /** {@return options passed to the OpenJML JVM before the classpath} */
    @Input
    public abstract ListProperty<String> getJvmArguments();

    /** {@return arguments passed to the application after its main class} */
    @Input
    public abstract ListProperty<String> getArguments();

    /** {@return the application's working directory, defaulting to the project directory} */
    @Internal
    public abstract DirectoryProperty getWorkingDirectory();

    /** {@return the directory containing the application's verification.log} */
    @OutputDirectory
    public abstract DirectoryProperty getReportDirectory();

    /** {@return Gradle's process execution service} */
    @Inject
    protected abstract ExecOperations getExecOperations();

    /**
     * Runs the application, failing on nonzero exit codes and preserving all output.
     * @throws IOException if the execution log cannot be written
     */
    @TaskAction
    public void run() throws IOException {
        var mainClass = getMainClass().getOrElse("");
        if (mainClass.isBlank())
            throw new GradleException(
                    "Configure application.mainClass or openjmlRacRun.mainClass before running RAC classes.");
        var application = getApplicationClassesDirectory().get().getAsFile();
        var runtime = new LinkedHashSet<>(List.of(application));
        runtime.addAll(getClasspath().getFiles());
        var reports = getReportDirectory().get().getAsFile().toPath();
        var inputs = new ArrayList<>(getSources().getFiles());
        inputs.addAll(runtime);
        inputs.addAll(getResourceDirectories().getFiles());
        inputs.add(getInstallationDirectory().get().getAsFile());
        inputs.add(getArchiveDirectory().get().getAsFile());
        OpenJmlExecution.separate(reports, inputs);
        var racOutput = application.toPath().toAbsolutePath().normalize();
        var entryPoint =
                racOutput.resolve(mainClass.replace('.', '/') + ".class").normalize();
        if (!entryPoint.startsWith(racOutput)
                || !Files.isRegularFile(racOutput.resolve(OpenJmlExecution.RAC_RECEIPT))
                || !Files.isRegularFile(entryPoint)) {
            throw new GradleException(
                    "OpenJML RAC compilation did not produce the application main class " + mainClass);
        }
        var mainModule = getMainModule().getOrElse("");
        var paths = OpenJmlModulePath.infer(
                !mainModule.isBlank(),
                runtime,
                mainModule.isBlank()
                        ? 0
                        : OpenJmlModulePath.javaFeature(
                                getInstallationDirectory().get().getAsFile().toPath()));
        var classpath = new ArrayList<>(paths.classpath());
        classpath.add(getInstallationDirectory().file("jmlruntime.jar").get().getAsFile());
        var classpathJar = OpenJmlExecution.classpathJar(reports, classpath);
        var modulePath = mainModule.isBlank()
                ? paths.modulePath()
                : OpenJmlExecution.applicationModule(
                        reports,
                        mainModule,
                        application,
                        paths.modulePath(),
                        getResourceDirectories().getFiles().stream()
                                .filter(File::isDirectory)
                                .toList());
        var arguments = OpenJmlExecution.runtimeArguments(
                reports, mainModule, mainClass, getArguments().get());
        var workingDirectory = getWorkingDirectory().get().getAsFile().toPath();
        var command = new ArrayList<>(OpenJmlExecution.launcher(getInstallationDirectory(), "java"));
        command.addAll(getJvmArguments().get());
        if (!mainModule.isBlank()) {
            var modules = OpenJmlExecution.stageModules(reports, modulePath);
            command.addAll(List.of(
                    "--module-path",
                    OpenJmlExecution.relative(workingDirectory, modules),
                    "--add-modules",
                    mainModule,
                    "--add-reads=" + mainModule + "=ALL-UNNAMED"));
            // Running the helper in the application module also permits inherited main methods in hidden packages.
            command.addAll(List.of(
                    "--patch-module",
                    mainModule + "=" + OpenJmlExecution.relative(workingDirectory, classpathJar),
                    "--class-path",
                    OpenJmlExecution.relative(workingDirectory, classpathJar),
                    "--module",
                    mainModule + "/" + OpenJmlRuntimeLauncher.class.getName()));
        } else {
            command.addAll(List.of("-jar", OpenJmlExecution.relative(workingDirectory, classpathJar)));
        }
        command.add(OpenJmlExecution.relative(workingDirectory, arguments));
        OpenJmlExecution.run(getExecOperations(), command, workingDirectory, reports, getLogger());
    }
}
