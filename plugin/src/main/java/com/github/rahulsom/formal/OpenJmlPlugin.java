package com.github.rahulsom.formal;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.JavaApplication;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.language.base.plugins.LifecycleBasePlugin;

/** Registers OpenJML static verification and independent runtime assertion checking tasks. */
public class OpenJmlPlugin implements Plugin<Project> {
    /** Creates the OpenJML plugin. */
    public OpenJmlPlugin() {}

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply(JavaPlugin.class);
        var extension = project.getExtensions().create("openjml", OpenJmlExtension.class);
        var main = project.getExtensions()
                .getByType(JavaPluginExtension.class)
                .getSourceSets()
                .getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        extension.getSources().from(main.getJava());
        extension.getSpecificationPath().from(main.getJava().getSourceDirectories());
        var runtimeDependencies = project.getConfigurations().named(main.getRuntimeClasspathConfigurationName());
        var resources = project.files(
                        project.provider(main.getOutput()::getResourcesDir),
                        main.getOutput().getDirs())
                .builtBy(project.getTasks().named(main.getProcessResourcesTaskName()));
        var runtimeInputs = project.files(runtimeDependencies, resources);
        var provision = project.getTasks().register("provisionOpenjml", OpenJmlProvisionTask.class, task -> {
            task.setGroup("build setup");
            task.setDescription("Downloads and installs the verified OpenJML JDK and solvers.");
            task.getVersion().convention(extension.getVersion());
            task.getDownloadBaseUrl().convention(extension.getDownloadBaseUrl());
            task.getToolSha256().convention(extension.getToolSha256());
            task.getOffline().set(project.getGradle().getStartParameter().isOffline());
            task.getArchiveDirectory()
                    .fileValue(project.getGradle()
                            .getGradleUserHomeDir()
                            .toPath()
                            .resolve("caches/formal-gradle/openjml")
                            .toFile());
            task.getInstallationDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("tools/openjml"));
        });
        var check = project.getTasks().register("openjmlCheck", OpenJmlTask.class, task -> {
            configure(project, extension, task);
            task.dependsOn(provision);
            task.getInstallationDirectory().set(provision.flatMap(OpenJmlProvisionTask::getInstallationDirectory));
            task.setDescription("Statically checks Java Modeling Language specifications with OpenJML.");
            task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
            task.getMode().set(OpenJmlTask.Mode.ESC);
            task.getClasspath().from(main.getCompileClasspath());
        });
        project.getTasks().named(LifecycleBasePlugin.CHECK_TASK_NAME).configure(task -> task.dependsOn(check));
        var compile = project.getTasks().register("openjmlRacCompile", OpenJmlTask.class, task -> {
            configure(project, extension, task);
            task.dependsOn(provision);
            task.getInstallationDirectory().set(provision.flatMap(OpenJmlProvisionTask::getInstallationDirectory));
            task.setDescription("Compiles Java sources with OpenJML runtime assertion checks.");
            task.setGroup(LifecycleBasePlugin.BUILD_GROUP);
            task.getMode().set(OpenJmlTask.Mode.RAC);
            task.getClasspath().from(main.getCompileClasspath());
            task.getDestinationDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("openjml/rac"));
        });
        provision.configure(task -> {
            var esc = check.get();
            var rac = compile.get();
            var sources = project.files(esc.getSources(), rac.getSources());
            var specifications = project.files(esc.getSpecificationPath(), rac.getSpecificationPath());
            var escClasspath = esc.getClasspath();
            var racClasspath = rac.getClasspath();
            var classpath = project.files(
                    project.provider(() -> lenient(escClasspath)), project.provider(() -> lenient(racClasspath)));
            // Ordering protects outputs when their producer is requested without adding the other compiler's
            // dependencies.
            task.mustRunAfter(
                    sources.getBuildDependencies(),
                    specifications.getBuildDependencies(),
                    classpath.getBuildDependencies(),
                    escClasspath.getBuiltBy(),
                    racClasspath.getBuiltBy());
            task.getSources().from(paths(project, sources));
            task.getSpecificationPath().from(paths(project, specifications));
            task.getClasspath().from(paths(project, classpath));
        });
        var racClasses = compile.flatMap(OpenJmlTask::getDestinationDirectory);
        var archivePath = provision
                .flatMap(OpenJmlProvisionTask::getArchiveDirectory)
                .map(directory -> directory.getAsFile().getAbsolutePath());
        check.configure(task -> task.getProtectedRuntimePaths().add(archivePath));
        // Missing runtime-only artifacts must not prevent offline static verification.
        var protectedRuntimeInputs = project.files(
                resources,
                runtimeDependencies.map(configuration -> configuration
                        .getIncoming()
                        .artifactView(view -> view.setLenient(true))
                        .getFiles()));
        var run = project.getTasks().register("openjmlRacRun", OpenJmlRunTask.class, task -> {
            task.setDescription("Runs the application with OpenJML runtime assertion checks.");
            task.setGroup("application");
            task.getInstallationDirectory().set(provision.flatMap(OpenJmlProvisionTask::getInstallationDirectory));
            task.getArchiveDirectory().set(provision.flatMap(OpenJmlProvisionTask::getArchiveDirectory));
            task.getWorkingDirectory().convention(project.getLayout().getProjectDirectory());
            task.getSources().from(compile.map(OpenJmlTask::getSources));
            task.getResourceDirectories().from(resources);
            protectedRuntimeInputs.from(project.provider(() -> lenient(task.getResourceDirectories())));
            task.getApplicationClassesDirectory().set(racClasses);
            task.getClasspath().from(racClasses, runtimeInputs, task.getResourceDirectories());
            var classpath = task.getClasspath();
            // The compiler owns its RAC output; including it in the guard would reject every destination.
            var additionalInputs = project.files(project.provider(() -> classpath.getFrom().stream()
                    .filter(input -> input != racClasses && input != runtimeInputs)
                    .map(OpenJmlPlugin::lenient)
                    .toList()));
            protectedRuntimeInputs.from(project.provider(() -> {
                var ownedOutput = OpenJmlExecution.canonical(racClasses.get().getAsFile());
                // Observing compiler output without an alias would invalidate the configuration cache when it is
                // created.
                return additionalInputs.getFiles().stream()
                        .filter(input -> !OpenJmlExecution.canonical(input).equals(ownedOutput)
                                || !OpenJmlExecution.ownedRacOutput(ownedOutput))
                        .toList();
            }));
            task.getReportDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("reports/openjmlRacRun"));
        });
        provision.configure(task -> {
            run.get();
            task.getProtectedRuntimePaths()
                    .set(project.provider(() -> protectedRuntimeInputs.getFiles().stream()
                            .map(File::getAbsolutePath)
                            .toList()));
        });
        compile.configure(task -> {
            run.get();
            task.getProtectedRuntimePaths()
                    .set(project.provider(() -> protectedRuntimeInputs.getFiles().stream()
                            .map(File::getAbsolutePath)
                            .toList()));
            task.getProtectedRuntimePaths().add(archivePath);
        });
        project.getPluginManager().withPlugin("application", applied -> {
            var application = project.getExtensions().getByType(JavaApplication.class);
            run.configure(task -> {
                task.getMainClass().convention(application.getMainClass());
                task.getMainModule().convention(application.getMainModule());
                task.getJvmArguments().convention(project.provider(application::getApplicationDefaultJvmArgs));
            });
        });
    }

    private static Provider<List<String>> paths(Project project, FileCollection files) {
        // Gradle 8 cannot restore JDK immutable lists inside provider-backed file collections.
        return project.provider(() ->
                files.getFiles().stream().map(File::getAbsolutePath).collect(Collectors.toCollection(ArrayList::new)));
    }

    private static Object lenient(Object input) {
        if (input instanceof Configuration configuration)
            return configuration
                    .getIncoming()
                    .artifactView(view -> view.setLenient(true))
                    .getFiles();
        if (input instanceof ConfigurableFileCollection files)
            return files.getFrom().stream().map(OpenJmlPlugin::lenient).toList();
        if (input instanceof Provider<?> provider) return provider.map(OpenJmlPlugin::lenient);
        // Groovy closures also implement Callable, including lazy inputs in Groovy build scripts.
        if (input instanceof Callable<?> callable) return (Callable<Object>) () -> lenient(callable.call());
        if (input instanceof Path || input instanceof FileCollection) return input;
        if (input instanceof Iterable<?> values)
            return StreamSupport.stream(values.spliterator(), false)
                    .map(OpenJmlPlugin::lenient)
                    .toList();
        if (input instanceof Object[] values)
            return Arrays.stream(values).map(OpenJmlPlugin::lenient).toList();
        return input;
    }

    private static void configure(Project project, OpenJmlExtension extension, OpenJmlTask task) {
        task.getSources().from(extension.getSources());
        task.getSpecificationPath().from(extension.getSpecificationPath());
        task.getArguments().set(extension.getArguments());
        task.getInferModulePath()
                .convention(project.getExtensions()
                        .getByType(JavaPluginExtension.class)
                        .getModularity()
                        .getInferModulePath());
        task.getWorkingDirectory().convention(project.getLayout().getProjectDirectory());
        task.getReportDirectory()
                .convention(project.getLayout().getBuildDirectory().dir("reports/" + task.getName()));
    }
}
