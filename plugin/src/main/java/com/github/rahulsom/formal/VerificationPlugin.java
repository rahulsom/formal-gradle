package com.github.rahulsom.formal;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.Directory;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskProvider;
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
            case LEAN -> LeanExtension.class;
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
                    if (extension instanceof LeanExtension lean)
                        lean.getDownloadBaseUrl().set(url);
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
        if (extension instanceof LeanExtension lean) {
            lean.getVersion()
                    .convention(project.getProviders()
                            .gradleProperty("formal.lean.version")
                            .orElse(LeanDistribution.VERSION));
            lean.getDownloadBaseUrl()
                    .convention(project.getProviders()
                            .gradleProperty("formal.lean.downloadBaseUrl")
                            .orElse(LeanDistribution.DEFAULT_DOWNLOAD_BASE_URL));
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
            case LEAN ->
                toolConfiguration(
                        project,
                        () -> LeanDistribution.forHost()
                                .dependencyNotation(
                                        extension instanceof LeanExtension lean
                                                ? lean.getVersion().get()
                                                : LeanDistribution.VERSION));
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

        Action<VerificationTask> configureVerifier = task -> {
            task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
            task.setDescription(description);
            task.getTool().set(tool);
            task.getOffline().set(offline);
            task.getToolDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("tools/" + name));
            task.getSourceDirectory().set(extension.getSourceDirectory());
            task.getCommandLine().set(extension.getCommandLine());
            var taskTool = task.getCommandLine()
                    .zip(needsTool, (command, needed) -> command.isEmpty() && needed)
                    .flatMap(needed -> needed ? resolvedTool : noTool);
            if (tool == VerificationTask.Tool.TLC) {
                Provider<String> noChecksum = project.getProviders().provider(() -> null);
                var checksum = extension
                        .getToolSha256()
                        .orElse(taskTool.map(artifact -> TlcDistribution.checksum(artifact.version())));
                task.getToolSha256()
                        .set(task.getCommandLine().flatMap(command -> command.isEmpty() ? checksum : noChecksum));
            } else {
                task.getToolSha256().set(extension.getToolSha256());
            }
            if (extension instanceof LeanExtension lean) {
                task.getToolVersion()
                        .set(taskTool.map(artifact ->
                                artifact.version().isBlank() ? lean.getVersion().get() : artifact.version()));
            } else {
                task.getToolVersion().set(taskTool.map(ToolArtifact::version));
            }
            task.getJvmArguments().set(extension.getJvmArguments());
            task.getArguments().set(extension.getArguments());
            task.getExportStates().set(extension.getExportStates());
            if (extension instanceof TlaPlusExtension tlaplus) {
                task.getExportCounterexamples().set(tlaplus.getExportCounterexamples());
            }
            task.getRequireExpectations().set(extension.getRequireExpectations());
            task.getExportDirectory().set(extension.getExportDirectory());
            // Included modules, export plans, and nested configurations affect verification too.
            task.getModelFiles().from(task.getSourceDirectory());
            task.getSpecifications().from(specifications);
            if (extension instanceof AlliumExtension allium) {
                task.getAlliumCommands().set(allium.getCommands());
                task.getDownloadBaseUrl().set(allium.getDownloadBaseUrl());
            }
            task.getToolFile().fileProvider(taskTool.map(ToolArtifact::file));
            task.getReportDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("reports/" + name));
        };
        var verify = project.getTasks().register(taskName, VerificationTask.class, configureVerifier);
        var conformance = conformanceSources(project, extension);
        if (tool != VerificationTask.Tool.LEAN) {
            configureAutomaticExports(
                    project,
                    extension,
                    verify.flatMap(VerificationTask::getCommandLine),
                    conformance.map(sources ->
                            !sources.get(ConformanceSources.AUTOMATIC_EXPORTS).isEmpty()));
        }
        if (tool == VerificationTask.Tool.ALLIUM) {
            registerAlliumCommands(project, configureVerifier);
        }

        var exportDirectory = tool == VerificationTask.Tool.LEAN
                ? verify.flatMap(VerificationTask::getReportDirectory)
                : verify.flatMap(VerificationTask::getExportDirectory);
        var exportFiles = project.files(exportDirectory).getAsFileTree().matching(patterns -> {
            if (tool == VerificationTask.Tool.LEAN) {
                patterns.include("**/verification.log");
            } else {
                patterns.include("**/*.dump", "**/*.tsv");
            }
        });
        var generated = project.files(exportFiles).builtBy(verify);
        var bindingsEnabled = registerBindings(
                project,
                extension,
                verify,
                conformance.map(sources -> sources.get(ConformanceSources.BINDINGS)),
                conformance.map(sources -> sources.get(ConformanceSources.AUTOMATIC_EXPORTS)),
                conformance.map(sources -> sources.get(ConformanceSources.VALIDATION)),
                conformance.map(sources -> sources.get(ConformanceSources.VALIDATION_INPUTS)));
        var states = verify.flatMap(VerificationTask::getExportStates);
        var enabled = switch (tool) {
            case LEAN -> bindingsEnabled;
            case TLC ->
                states.zip(
                        verify.flatMap(VerificationTask::getExportCounterexamples),
                        (primary, traces) -> primary || traces);
            default -> states;
        };
        // Gradle 8 needs file collections on both branches to restore this provider from its configuration cache.
        var noExports = project.files();
        var testInputs = enabled.map(exports -> exports ? generated : noExports);
        var arguments = project.getObjects().newInstance(ExportedStatesArguments.class);
        arguments.getLanguage().set(name);
        arguments.getEnabled().set(enabled);
        arguments.getDirectory().set(exportDirectory);
        project.getPluginManager()
                .withPlugin(
                        "java",
                        ignored -> project.getTasks().named("test", Test.class, test -> {
                            // Source-dependent defaults must participate in task graph calculation before exports
                            // exist.
                            test.dependsOn((Callable<?>) () -> enabled.get() ? List.of(verify) : List.of());
                            test.getInputs()
                                    .files(testInputs)
                                    .withPropertyName(name + "ExportedStates")
                                    .withPathSensitivity(PathSensitivity.RELATIVE);
                            test.getJvmArgumentProviders().add(arguments);
                        }));

        project.getTasks().named(LifecycleBasePlugin.CHECK_TASK_NAME).configure(task -> task.dependsOn(verify));
    }

    private Provider<Boolean> registerBindings(
            Project project,
            VerificationExtension extension,
            TaskProvider<VerificationTask> verify,
            Provider<List<String>> schemas,
            Provider<List<String>> primarySchemas,
            Provider<List<String>> validation,
            Provider<List<String>> validationInputs) {
        var format = StateBindings.Format.valueOf(tool.name());
        boolean lean = tool == VerificationTask.Tool.LEAN;
        var empty = project.files();
        var hasSchemas = schemas.map(paths -> !paths.isEmpty());
        var inputPaths = schemas.zip(validationInputs, (paths, invalid) -> {
            var inputs = ConformanceSources.bindingInputs(paths, format);
            inputs.addAll(invalid);
            return inputs;
        });
        var objects = project.getObjects();
        var bindingFiles = inputPaths.zip(extension.getSourceDirectory(), (inputs, directory) -> {
            if (inputs.isEmpty()) return empty;
            return ConformanceSources.bindingFiles(directory, inputs, objects);
        });
        var externalBindingInputs = inputPaths.zip(
                extension.getSourceDirectory(),
                (inputs, directory) -> ConformanceSources.externalBindingInputs(directory, inputs));
        String language = tool.name().toLowerCase(Locale.ROOT);
        String taskSuffix = switch (tool) {
            case TLC -> "Tlc";
            case ALLOY -> "Alloy";
            case ALLIUM -> "Allium";
            case LEAN -> "Lean";
        };
        var generate = project.getTasks()
                .register("generate" + taskSuffix + "Bindings", StateBindingsTask.class, task -> {
                    task.setDescription(
                            lean
                                    ? "Generates Java test bindings from Lean verification reports."
                                    : "Generates Java test bindings for " + taskSuffix + " state exports.");
                    task.getFormat().set(format);
                    task.getBindingPackage().set(bindingPackage(project, extension));
                    task.getSourceDirectory().set(extension.getSourceDirectory());
                    task.getSchemaPaths().set(schemas);
                    task.getValidationPaths().set(validation);
                    if (tool == VerificationTask.Tool.TLC)
                        task.getPrimarySchemaPaths().set(primarySchemas);
                    else task.getPrimarySchemaPaths().set(List.of());
                    task.getBindingFiles().from(bindingFiles);
                    task.getExternalBindingInputs().set(externalBindingInputs);
                    task.getOutputDirectory()
                            .set(project.getLayout()
                                    .getBuildDirectory()
                                    .dir("generated/sources/" + language + "/test/java"));
                    if (lean) {
                        var reports = verify.flatMap(VerificationTask::getReportDirectory);
                        Provider<Directory> noReports = project.getProviders().provider(() -> null);
                        task.dependsOn((Callable<?>) () -> hasSchemas.get() ? List.of(verify) : List.of());
                        task.getReportDirectory().set(hasSchemas.flatMap(selected -> selected ? reports : noReports));
                    }
                });
        var generated = project.files(generate.flatMap(StateBindingsTask::getOutputDirectory))
                .builtBy(generate);
        var testSources = hasSchemas.map(selected -> selected ? generated : empty);
        project.getPluginManager().withPlugin("java", ignored -> {
            project.getExtensions()
                    .getByType(JavaPluginExtension.class)
                    .getSourceSets()
                    .named("test", test -> test.getJava().srcDir(testSources));
            // Gradle cleans the task's previous outputs when the last binding input disappears.
            project.getTasks().named("compileTestJava", task -> task.dependsOn(generate));
        });
        return hasSchemas;
    }

    private Provider<Map<String, List<String>>> conformanceSources(Project project, VerificationExtension extension) {
        var discovered = project.getProviders().of(ConformanceSources.class, spec -> {
            var parameters = spec.getParameters();
            parameters.getDirectory().set(extension.getSourceDirectory());
            parameters.getFilePattern().set(filePattern);
            parameters.getIncludes().set(extension.getIncludes());
            parameters.getExcludes().set(extension.getExcludes());
            parameters.getTool().set(tool);
            parameters
                    .getInferBindings()
                    .set(extension.getBindingPackage().map(ignored -> true).orElse(false));
        });
        var empty = project.getProviders().provider(() -> ConformanceSources.result(List.of(), List.of()));
        return extension.getGenerateBindings().flatMap(enabled -> enabled ? discovered : empty);
    }

    private Provider<String> bindingPackage(Project project, VerificationExtension extension) {
        return extension.getBindingPackage().orElse(project.provider(() -> {
            var group = project.getGroup().toString();
            return Arrays.stream(group.split("\\.", -1)).allMatch(StateBindings::isIdentifier)
                    ? group
                    : "formal.generated." + name;
        }));
    }

    private void registerAlliumCommands(Project project, Action<VerificationTask> configureVerifier) {
        for (var command : List.of("analyse", "plan", "parse")) {
            var commandTask = "allium" + Character.toUpperCase(command.charAt(0)) + command.substring(1);
            project.getTasks().register(commandTask, VerificationTask.class, task -> {
                configureVerifier.execute(task);
                task.setDescription("Runs Allium " + command + " on specifications.");
                task.getAlliumCommands().set(List.of(command));
                task.getVerifyAlliumSnapshots().set(false);
                task.getExportStates().set(false);
                // Each task owns its cleanup roots so independent commands preserve checks and Java exports.
                task.getReportDirectory()
                        .set(project.getLayout().getBuildDirectory().dir("reports/" + commandTask));
                task.getExportDirectory()
                        .set(project.getLayout().getBuildDirectory().dir("formal/" + commandTask));
            });
        }
    }

    private void configureAutomaticExports(
            Project project,
            VerificationExtension extension,
            Provider<List<String>> commandLine,
            Provider<Boolean> hasExportableBindings) {
        project.getPluginManager()
                .withPlugin(
                        "java",
                        ignored -> extension
                                .getExportStates()
                                .convention(hasExportableBindings.zip(
                                        commandLine, (hasBindings, command) -> hasBindings && command.isEmpty())));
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
        if (tool != VerificationTask.Tool.ALLIUM && tool != VerificationTask.Tool.LEAN) {
            attributes.attribute(
                    LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                    objects.named(LibraryElements.class, LibraryElements.JAR));
        }
        configuration.defaultDependencies(dependencies -> {
            String coordinates = defaultCoordinates.get();
            if (coordinates != null) dependencies.add(project.getDependencies().create(coordinates));
        });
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
