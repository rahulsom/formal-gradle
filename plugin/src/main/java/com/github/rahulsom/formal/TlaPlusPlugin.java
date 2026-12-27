package com.github.rahulsom.formal;

import java.io.File;
import java.net.URI;
import java.util.List;
import java.util.concurrent.Callable;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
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
        distribution.defaultDependencies(dependencies -> dependencies.add(project.getDependencies()
                .create(TlapsDistribution.forHost()
                        .dependencyNotation(extension.getTlapsVersion().get()))));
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
                    return new ProofDistribution(artifact.getFile(), version);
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
            var selected = task.getCommandLine()
                    .zip(needsTool, (command, needed) -> command.isEmpty() && needed)
                    .flatMap(needed -> needed ? resolved : noTool);
            task.getToolFile().fileProvider(selected.map(ProofDistribution::file));
            task.getToolVersion().set(selected.map(ProofDistribution::version).orElse(extension.getTlapsVersion()));
            task.getDownloadBaseUrl().set(extension.getTlapsDownloadBaseUrl());
            task.getToolSha256().set(extension.getTlapsToolSha256());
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

    private record ProofPatterns(List<String> includes, List<String> excludes) {}

    private record ProofDistribution(File file, String version) {}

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
