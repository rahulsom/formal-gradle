package com.github.rahulsom.formal;

import java.io.File;
import java.net.URI;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ExternalModuleDependency;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.repositories.IvyArtifactRepository;
import org.gradle.api.provider.Provider;
import org.gradle.language.base.plugins.LifecycleBasePlugin;

/**
 * Registers TLC and optional TLAPS, Quint, and Apalache verification under the {@code tlaplus} extension.
 */
public class TlaPlusPlugin extends VerificationPlugin {
    /** Creates the plugin for TLA+ model checking and proof checking. */
    public TlaPlusPlugin() {
        super("tlaplus", "tlc", "Checks TLA+ models with TLC.", "**/*.cfg", VerificationTask.Tool.TLC);
    }

    URI tlapsReleasesApi(Project project) {
        return TlapsDistribution.GITHUB_RELEASES;
    }

    @Override
    public void apply(Project project) {
        super.apply(project);
        var extension = project.getExtensions().getByType(TlaPlusExtension.class);
        TlaTools.register(project, extension);
        extension
                .getTlapsDownloadBaseUrl()
                .convention(project.getProviders()
                        .gradleProperty("formal.tlaps.downloadBaseUrl")
                        .orElse(TlapsDistribution.DEFAULT_DOWNLOAD_BASE_URL));
        extension.tlapsRepository(url -> addProofRepository(project, url));
        var distribution = project.getConfigurations().create("tlapsTool");
        distribution.setDescription("TLAPS proof checker distribution");
        distribution.setCanBeConsumed(false);
        distribution.setTransitive(false);
        var leases = project.getGradle()
                .getSharedServices()
                .registerIfAbsent(
                        "formalGradleRollingTlapsLeases:" + project.getPath(),
                        RollingTlapsArchive.Leases.class,
                        spec -> {});
        var defaultDependency = new AtomicReference<DefaultProofDependency>();
        distribution.defaultDependencies(dependencies -> {
            var notation = TlapsDistribution.forHost()
                    .dependencyNotation(extension.getTlapsVersion().get());
            var dependency =
                    (ExternalModuleDependency) project.getDependencies().create(notation);
            // Parse fresh notation so the snapshot shares no mutable artifact selectors with the default.
            var snapshot = (ExternalModuleDependency) project.getDependencies().create(notation);
            defaultDependency.set(new DefaultProofDependency(dependency, snapshot));
            dependencies.add(dependency);
        });
        distribution.withDependencies(dependencies -> {
            for (var dependency : dependencies.withType(ExternalModuleDependency.class)) {
                var version = dependency.getVersion();
                if ("org.tlaplus".equals(dependency.getGroup())
                        && "tlapm".equals(dependency.getName())
                        && version != null
                        && (version.endsWith("-pre") || version.endsWith("-SNAPSHOT"))) {
                    dependency.setChanging(true);
                }
            }
        });
        distribution.getResolutionStrategy().cacheChangingModulesFor(0, "seconds");
        var resolved = distribution
                .getIncoming()
                .getArtifacts()
                .getResolvedArtifacts()
                .map(artifacts -> {
                    if (artifacts.size() != 1) {
                        throw new GradleException(
                                "Expected one verifier distribution on tlapsTool, got " + artifacts.size());
                    }
                    var artifact = artifacts.iterator().next();
                    var version = artifact.getId().getComponentIdentifier() instanceof ModuleComponentIdentifier module
                            ? module.getVersion()
                            : "";
                    return new ProofDistribution(artifact.getFile(), version, null);
                });
        Provider<ProofDistribution> noTool = project.getProviders().provider(() -> null);
        boolean offline = project.getGradle().getStartParameter().isOffline();
        var patterns = extension.getTlapsIncludes().zip(extension.getTlapsExcludes(), ProofPatterns::new);
        var modules = extension
                .getSourceDirectory()
                .zip(
                        patterns,
                        (directory, selection) -> VerifierSources.matching(
                                directory, "**/*.tla", selection.includes(), selection.excludes()));
        var proofs = project.getTasks().register("tlaps", TlapsTask.class, task -> {
            task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
            task.setDescription("Checks TLA+ proofs with TLAPS.");
            task.getSourceDirectory().set(extension.getSourceDirectory());
            task.getModules().from(modules);
            task.getCommandLine().convention(extension.getTlapsCommandLine());
            var needsTool = project.getProviders()
                    .of(
                            ProofSources.class,
                            spec -> spec.getParameters().getModules().from(task.getModules()));
            task.getToolSha256().set(extension.getTlapsToolSha256());
            task.usesService(leases);
            var rolling = project.getProviders().of(RollingTlapsArchive.class, spec -> {
                spec.getParameters()
                        .getCacheDirectory()
                        .fileValue(project.getGradle()
                                .getGradleUserHomeDir()
                                .toPath()
                                .resolve("caches/formal-gradle/tlaps")
                                .toFile());
                spec.getParameters().getReleasesApi().set(tlapsReleasesApi(project));
                spec.getParameters().getOffline().set(offline);
                spec.getParameters().getLeases().set(leases);
                spec.getParameters().getPinnedSha256().set(task.getToolSha256());
            });
            var selected = task.getCommandLine()
                    .zip(needsTool, (command, needed) -> command.isEmpty() && needed)
                    .flatMap(needed -> {
                        if (!needed) return noTool;
                        if (!extension.getTlapsDirectGitHubDownload().get()) return resolved;
                        var version = extension.getTlapsVersion().get();
                        if (!TlapsDistribution.VERSION.equals(version)) return resolved;
                        var dependencies = distribution.getIncoming().getDependencies();
                        var original = defaultDependency.get();
                        if (dependencies.size() != 1
                                || original == null
                                || !original.matches(dependencies.iterator().next())) {
                            return resolved;
                        }
                        var platform = TlapsDistribution.forHost();
                        var upstream = platform.downloadUri(TlapsDistribution.DEFAULT_DOWNLOAD_BASE_URL, version);
                        var configured = platform.downloadUri(
                                extension.getTlapsDownloadBaseUrl().get(), version);
                        if (upstream.equals(configured)) {
                            return rolling.map(
                                    archive -> new ProofDistribution(archive.file(), version, archive.sha256()));
                        }
                        return resolved;
                    });
            task.getToolFile().fileProvider(selected.map(ProofDistribution::file));
            task.getToolVersion().set(selected.map(ProofDistribution::version).orElse(extension.getTlapsVersion()));
            task.getDownloadBaseUrl().set(extension.getTlapsDownloadBaseUrl());
            task.getResolvedToolSha256().set(selected.map(ProofDistribution::sha256));
            task.getOffline().set(offline);
            task.getToolDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("tools/tlaps"));
            task.getReportDirectory()
                    .convention(project.getLayout().getBuildDirectory().dir("reports/tlaps"));
        });
        var enabled = extension.getTlapsEnabled();
        project.getTasks()
                .named(LifecycleBasePlugin.CHECK_TASK_NAME)
                .configure(task -> task.dependsOn((Callable<?>) () -> enabled.get() ? List.of(proofs) : List.of()));
    }

    private record DefaultProofDependency(ExternalModuleDependency dependency, ExternalModuleDependency snapshot) {
        boolean matches(Dependency candidate) {
            return candidate == dependency
                    && dependency.getVersionConstraint().equals(snapshot.getVersionConstraint())
                    && dependency.getArtifacts().equals(snapshot.getArtifacts());
        }
    }

    private record ProofPatterns(List<String> includes, List<String> excludes) {}

    private record ProofDistribution(File file, String version, String sha256) {}

    private static void addProofRepository(Project project, String url) {
        // Validate mirrors before registering them, including credentials and path-shaping suffixes.
        TlapsDistribution.forPlatform("Linux", "amd64").downloadUri(url, TlapsDistribution.VERSION);
        project.getRepositories().exclusiveContent(content -> {
            content.forRepository(() -> project.getRepositories().ivy(repository -> {
                repository.setName("tlapsReleases");
                repository.setUrl(URI.create(url));
                repository.patternLayout(pattern -> {
                    pattern.artifact("[revision]/[artifact]-[revision]-[classifier].[ext]");
                    pattern.artifact("[revision]/tlaps-1.5.0-[classifier].[ext]");
                });
                repository.metadataSources(IvyArtifactRepository.MetadataSources::artifact);
            }));
            content.filter(filter -> filter.includeModule("org.tlaplus", "tlapm"));
        });
    }
}
