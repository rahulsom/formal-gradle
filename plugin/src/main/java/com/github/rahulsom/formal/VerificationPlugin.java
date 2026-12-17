package com.github.rahulsom.formal;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.FileTree;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.testing.Test;
import org.gradle.language.base.plugins.LifecycleBasePlugin;

abstract class VerificationPlugin implements Plugin<Project> {
    private final String name;
    private final String taskName;
    private final String description;
    private final String filePattern;
    private final VerificationTask.Tool tool;

    VerificationPlugin(
            String name, String taskName, String description, String filePattern, VerificationTask.Tool tool) {
        this.name = name;
        this.taskName = taskName;
        this.description = description;
        this.filePattern = filePattern;
        this.tool = tool;
    }

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply(LifecycleBasePlugin.class);
        project.getPluginManager().apply(ConformanceTestPlugin.class);
        Class<? extends VerificationExtension> extensionType = switch (tool) {
            case ALLIUM -> AlliumExtension.class;
            case TLC -> TlaPlusExtension.class;
            case ALLOY -> VerificationExtension.class;
        };
        VerificationExtension extension = project.getExtensions().create(name, extensionType);
        extension
                .getSourceDirectory()
                .convention(project.getLayout().getProjectDirectory().dir("src/main/" + name));
        extension.getIncludes().convention(List.of(filePattern));
        extension.getExcludes().convention(List.of());
        extension.getCommandLine().convention(List.of());
        extension.getJvmArguments().convention(List.of("-Xmx512m"));
        extension.getArguments().convention(tool == VerificationTask.Tool.TLC ? TlcDistribution.ARGUMENTS : List.of());
        extension.getExportStates().convention(false);
        extension.getGenerateBindings().convention(true);
        extension.getRequireExpectations().convention(false);
        extension
                .getExportDirectory()
                .convention(project.getLayout().getBuildDirectory().dir("formal/" + name));
        extension.repositories(
                url -> {
                    VerifierRepository.add(project, name, tool, url);
                    if (extension instanceof AlliumExtension allium)
                        allium.getDownloadBaseUrl().set(url);
                },
                VerifierRepository.upstream(tool));
        boolean offline = project.getGradle().getStartParameter().isOffline();

        if (extension instanceof AlliumExtension allium) {
            allium.getCommands().convention(List.of("check"));
            allium.getDownloadBaseUrl()
                    .convention(project.getProviders()
                            .gradleProperty("formal.allium.downloadBaseUrl")
                            .orElse(AlliumDistribution.DEFAULT_DOWNLOAD_BASE_URL));
        }
        var includes = extension.getIncludes();
        var excludes = extension.getExcludes();
        var specifications = extension
                .getSourceDirectory()
                .map(directory -> VerifierSources.matching(directory, filePattern, includes.get(), excludes.get()));
        Configuration toolDependency = switch (tool) {
            case ALLIUM ->
                toolConfiguration(
                        project, () -> AlliumDistribution.forHost().dependencyNotation(AlliumDistribution.VERSION));
            case TLC -> toolConfiguration(project, () -> "org.lamport:tla2tools:" + TlcDistribution.VERSION + "@jar");
            case ALLOY -> toolConfiguration(project, () -> "org.alloytools:org.alloytools.alloy.dist:6.2.0@jar");
        };
        var needsTool = project.getProviders().of(VerifierSources.class, spec -> {
            var parameters = spec.getParameters();
            parameters.getDirectory().set(extension.getSourceDirectory());
            parameters.getFilePattern().set(filePattern);
            parameters.getIncludes().set(extension.getIncludes());
            parameters.getExcludes().set(extension.getExcludes());
            parameters.getRequiresTlcModule().set(tool == VerificationTask.Tool.TLC);
        });
        String configurationName = toolDependency.getName();
        var resolvedTool = toolDependency
                .getIncoming()
                .getArtifacts()
                .getResolvedArtifacts()
                .map(artifacts -> onlyArtifact(artifacts, configurationName));
        Provider<ToolArtifact> noTool = project.getProviders().provider(() -> null);
        // Source eligibility affects dependency resolution and must be tracked across configuration cache reuse.
        var selectedTool = extension
                .getCommandLine()
                .zip(needsTool, (command, needed) -> command.isEmpty() && needed)
                .flatMap(needed -> needed ? resolvedTool : noTool);

        if (tool == VerificationTask.Tool.TLC) {
            extension
                    .getToolSha256()
                    .convention(selectedTool.map(artifact -> TlcDistribution.checksum(artifact.version())));
        }

        var verify = project.getTasks().register(taskName, VerificationTask.class, task -> {
            task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
            task.setDescription(description);
            task.getTool().set(tool);
            task.getOffline().set(offline);
            task.getToolDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("tools/" + name));
            task.getSourceDirectory().set(extension.getSourceDirectory());
            task.getCommandLine().set(extension.getCommandLine());
            task.getToolSha256().set(extension.getToolSha256());
            task.getJvmArguments().set(extension.getJvmArguments());
            task.getArguments().set(extension.getArguments());
            task.getExportStates().set(extension.getExportStates());
            if (extension instanceof TlaPlusExtension tlaplus) {
                task.getExportCounterexamples().set(tlaplus.getExportCounterexamples());
            }
            task.getRequireExpectations().set(extension.getRequireExpectations());
            task.getExportDirectory().set(extension.getExportDirectory());
            // Included modules, export plans, and nested configurations affect verification too.
            task.getModelFiles().from(extension.getSourceDirectory());
            task.getSpecifications().from(specifications);
            if (extension instanceof AlliumExtension allium) {
                task.getAlliumCommands().set(allium.getCommands());
                task.getDownloadBaseUrl().set(allium.getDownloadBaseUrl());
            }
            task.getToolFile().fileProvider(selectedTool.map(ToolArtifact::file));
            task.getToolVersion().set(selectedTool.map(ToolArtifact::version));
            task.getReportDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("reports/" + name));
            task.getOutputs().upToDateWhen(ignored -> false);
        });

        var exportFiles = project.files(extension.getExportDirectory())
                .getAsFileTree()
                .matching(patterns -> patterns.include("**/*.dump", "**/*.tsv"));
        var generated = project.files(exportFiles).builtBy(verify);
        var enabled = extension instanceof TlaPlusExtension tlaplus
                ? extension
                        .getExportStates()
                        .zip(tlaplus.getExportCounterexamples(), (states, traces) -> states || traces)
                : extension.getExportStates();
        // Gradle 8 needs file collections on both branches to restore this provider from its configuration cache.
        var noExports = project.files();
        var testInputs = enabled.map(exports -> exports ? generated : noExports);
        var arguments = project.getObjects().newInstance(ExportedStatesArguments.class);
        arguments.getLanguage().set(name);
        arguments.getEnabled().set(enabled);
        arguments.getDirectory().set(extension.getExportDirectory());
        project.getPluginManager()
                .withPlugin(
                        "java",
                        ignored -> project.getTasks().named("test", Test.class, test -> {
                            test.getInputs()
                                    .files(testInputs)
                                    .withPropertyName(name + "ExportedStates")
                                    .withPathSensitivity(PathSensitivity.RELATIVE);
                            test.getJvmArgumentProviders().add(arguments);
                        }));

        registerBindings(project, extension, specifications);
        project.getTasks().named(LifecycleBasePlugin.CHECK_TASK_NAME).configure(task -> task.dependsOn(verify));
    }

    private void registerBindings(Project project, VerificationExtension extension, Provider<FileTree> specifications) {
        var format = StateBindings.Format.valueOf(tool.name());
        String language = tool.name().toLowerCase(Locale.ROOT);
        String taskSuffix = switch (tool) {
            case TLC -> "Tlc";
            case ALLOY -> "Alloy";
            case ALLIUM -> "Allium";
        };
        var files = project.files(extension.getSourceDirectory())
                .getAsFileTree()
                .matching(patterns -> {
                    patterns.include("**/*.bindings", "**/*" + format.extension);
                    if (tool != VerificationTask.Tool.TLC) {
                        patterns.include("**/*.export");
                    }
                });
        var empty = project.files();
        var selected = project.files(specifications);
        var infer = extension.getBindingPackage().map(ignored -> true).orElse(false);
        var generate = project.getTasks()
                .register("generate" + taskSuffix + "Bindings", StateBindingsTask.class, task -> {
                    task.setDescription("Generates Java test bindings for " + taskSuffix + " state exports.");
                    task.getFormat().set(format);
                    task.getBindingPackage().set(extension.getBindingPackage());
                    task.getSpecifications()
                            .from(extension
                                    .getGenerateBindings()
                                    .zip(infer, (enabled, discover) -> enabled && discover ? selected : empty));
                    task.getSourceDirectory().set(extension.getSourceDirectory());
                    task.getBindingFiles()
                            .from(extension.getGenerateBindings().map(enabled -> enabled ? files : empty));
                    task.getOutputDirectory()
                            .set(project.getLayout()
                                    .getBuildDirectory()
                                    .dir("generated/sources/" + language + "/test/java"));
                });
        var generated = project.files(generate.flatMap(StateBindingsTask::getOutputDirectory))
                .builtBy(generate);
        var enabledSources = extension.getGenerateBindings().map(enabled -> enabled ? generated : empty);
        project.getPluginManager()
                .withPlugin(
                        "java",
                        ignored -> project.getExtensions()
                                .getByType(JavaPluginExtension.class)
                                .getSourceSets()
                                .named("test", test -> test.getJava().srcDir(enabledSources)));
    }

    private Configuration toolConfiguration(Project project, Supplier<String> defaultCoordinates) {
        var configuration = project.getConfigurations().create(name + "Tool");
        configuration.setDescription("Verifier distribution for " + taskName);
        configuration.setCanBeConsumed(false);
        configuration.setTransitive(false);
        var attributes = configuration.getAttributes();
        var objects = project.getObjects();
        attributes.attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.class, Category.LIBRARY));
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.class, Usage.JAVA_RUNTIME));
        if (tool != VerificationTask.Tool.ALLIUM) {
            attributes.attribute(
                    LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                    objects.named(LibraryElements.class, LibraryElements.JAR));
        }
        configuration.defaultDependencies(
                dependencies -> dependencies.add(project.getDependencies().create(defaultCoordinates.get())));
        return configuration;
    }

    private static ToolArtifact onlyArtifact(Set<ResolvedArtifactResult> artifacts, String configuration) {
        if (artifacts.size() != 1) {
            throw new GradleException(
                    "Expected one verifier distribution on " + configuration + ", got " + artifacts.size());
        }
        var artifact = artifacts.iterator().next();
        String version = artifact.getId().getComponentIdentifier() instanceof ModuleComponentIdentifier module
                ? module.getVersion()
                : "";
        return new ToolArtifact(artifact.getFile(), version);
    }

    private record ToolArtifact(File file, String version) {}
}
