package com.github.rahulsom.formal;

import java.io.File;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.repositories.IvyArtifactRepository;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.language.base.plugins.LifecycleBasePlugin;

final class TlaTools {
    private TlaTools() {}

    static void register(Project project, TlaPlusExtension extension) {
        project.getPluginManager().apply("jvm-toolchains");
        var toolchains = project.getExtensions().getByType(JavaToolchainService.class);
        extension
                .getApalacheJavaLauncher()
                .convention(
                        toolchains.launcherFor(spec -> spec.getLanguageVersion().set(JavaLanguageVersion.of(21))));
        extension.quintRepository(url -> addRepository(project, TlaToolDistribution.quint(), url));
        extension.apalacheRepository(url -> addRepository(project, TlaToolDistribution.apalache(), url));
        register(
                project,
                extension,
                "quint",
                "**/*.qnt",
                TlaToolDistribution::quint,
                extension.getQuintEnabled(),
                extension.getQuintVersion(),
                extension.getQuintIncludes(),
                extension.getQuintExcludes(),
                extension.getQuintCommandLine(),
                extension.getQuintArguments(),
                extension.getQuintToolSha256(),
                extension.getQuintDownloadBaseUrl());
        register(
                project,
                extension,
                "apalache",
                "**/*.tla",
                TlaToolDistribution::apalache,
                extension.getApalacheEnabled(),
                extension.getApalacheVersion(),
                extension.getApalacheIncludes(),
                extension.getApalacheExcludes(),
                extension.getApalacheCommandLine(),
                extension.getApalacheArguments(),
                extension.getApalacheToolSha256(),
                extension.getApalacheDownloadBaseUrl());
    }

    private static void register(
            Project project,
            TlaPlusExtension extension,
            String name,
            String pattern,
            Supplier<TlaToolDistribution> distribution,
            Property<Boolean> enabled,
            Property<String> version,
            ListProperty<String> includes,
            ListProperty<String> excludes,
            ListProperty<String> commandLine,
            ListProperty<String> arguments,
            Property<String> checksum,
            Property<String> downloadBaseUrl) {
        downloadBaseUrl.convention(project.getProviders()
                .gradleProperty("formal." + name + ".downloadBaseUrl")
                .orElse(
                        name.equals("quint")
                                ? TlaToolDistribution.QUINT_DOWNLOAD_BASE_URL
                                : TlaToolDistribution.APALACHE_DOWNLOAD_BASE_URL));
        boolean offline = project.getGradle().getStartParameter().isOffline();
        var configuration = project.getConfigurations().create(name + "Tool");
        configuration.setDescription(name + " verifier distribution");
        configuration.setCanBeConsumed(false);
        configuration.setTransitive(false);
        configuration.defaultDependencies(dependencies -> dependencies.add(
                project.getDependencies().create(distribution.get().dependencyNotation(version.get()))));
        var resolved = configuration
                .getIncoming()
                .getArtifacts()
                .getResolvedArtifacts()
                .map(artifacts -> {
                    if (artifacts.size() != 1)
                        throw new GradleException(
                                "Expected one verifier distribution on " + name + "Tool, got " + artifacts.size());
                    var artifact = artifacts.iterator().next();
                    var resolvedVersion =
                            artifact.getId().getComponentIdentifier() instanceof ModuleComponentIdentifier module
                                    ? module.getVersion()
                                    : version.get();
                    return new ToolArtifact(artifact.getFile(), resolvedVersion);
                });
        Provider<ToolArtifact> noTool = project.getProviders().provider(() -> null);
        var patterns = includes.zip(excludes, Patterns::new);
        var modules = extension
                .getSourceDirectory()
                .zip(
                        patterns,
                        (directory, selection) -> VerifierSources.matching(
                                directory, pattern, selection.includes(), selection.excludes()));
        var verifier = project.getTasks().register(name, TlaToolTask.class, task -> {
            task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
            task.setDescription(
                    name.equals("quint") ? "Runs Quint specification tests." : "Checks TLA+ models with Apalache.");
            task.getTool().set(name);
            task.getSourceDirectory().set(extension.getSourceDirectory());
            task.getModules().from(modules);
            task.getCommandLine().convention(commandLine);
            task.getArguments().convention(arguments);
            var needsTool = project.getProviders()
                    .of(
                            ProofSources.class,
                            spec -> spec.getParameters().getModules().from(task.getModules()));
            var managedToolNeeded =
                    task.getCommandLine().zip(needsTool, (command, needed) -> command.isEmpty() && needed);
            if (name.equals("apalache")) {
                Provider<JavaLauncher> noLauncher = project.getProviders().provider(() -> null);
                task.getJavaLauncher()
                        .set(managedToolNeeded.flatMap(
                                needed -> needed ? extension.getApalacheJavaLauncher() : noLauncher));
            }
            var selected = managedToolNeeded.flatMap(needed -> needed ? resolved : noTool);
            task.getToolFile().fileProvider(selected.map(ToolArtifact::file));
            task.getToolVersion().set(selected.map(ToolArtifact::version).orElse(version));
            Provider<String> noChecksum = project.getProviders().provider(() -> null);
            task.getToolSha256().set(managedToolNeeded.flatMap(needed -> needed ? checksum : noChecksum));
            task.getDownloadBaseUrl().set(downloadBaseUrl);
            task.getOffline().set(offline);
            task.getToolDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("tools/" + name));
            task.getReportDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("reports/" + name));
        });
        project.getTasks()
                .named(LifecycleBasePlugin.CHECK_TASK_NAME)
                .configure(task -> task.dependsOn((Callable<?>) () -> enabled.get() ? List.of(verifier) : List.of()));
    }

    private static void addRepository(Project project, TlaToolDistribution distribution, String url) {
        var uri = TlaToolDistribution.repositoryUri(url);
        project.getRepositories().exclusiveContent(content -> {
            content.forRepository(() -> project.getRepositories().ivy(repository -> {
                repository.setName(distribution.name() + "Releases");
                repository.setUrl(uri);
                repository.patternLayout(pattern -> pattern.artifact(distribution.artifactPattern()));
                repository.metadataSources(IvyArtifactRepository.MetadataSources::artifact);
            }));
            content.filter(filter -> filter.includeModule(distribution.group(), distribution.name()));
        });
    }

    private record Patterns(List<String> includes, List<String> excludes) {}

    private record ToolArtifact(File file, String version) {}
}
