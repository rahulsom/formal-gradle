package com.github.rahulsom.formal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.file.FileTree;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;

/** Runs a provisioned or local TLA+ Proof Manager on selected TLA+ modules. */
@CacheableTask
public abstract class TlapsTask extends DefaultTask {
    /** Creates the Gradle proof checking task. */
    public TlapsTask() {
        getOutputs().upToDateWhen(task -> ((TlapsTask) task).canReuseExistingOutputs());
        getOutputs()
                .doNotCacheIf(
                        "A custom TLAPS launcher or SMT solver can use undeclared inputs",
                        task -> !((TlapsTask) task).canReuseResults());
    }

    /** {@return the platform running the managed proof checker} */
    @Input
    public List<String> getVerifierRuntime() {
        return VerifierProcess.runtimeIdentity();
    }

    /** {@return whether TLAPS inherits an external SMT solver override} */
    @Input
    public boolean isSmtSolverOverridden() {
        return System.getenv("TLAPM_SMT_SOLVER") != null;
    }

    /** {@return the TLAPS obligation flattening setting, if present in the environment} */
    @Input
    @Optional
    public String getFlattenSetting() {
        return System.getenv("TLAPM_FLATTEN");
    }

    /** {@return the TLA+ source root used for source-relative report paths} */
    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    /** {@return all source files that can affect proofs, including imported helpers} */
    @InputFiles
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public FileTree getSourceFiles() {
        return getSourceDirectory().getAsFileTree();
    }

    /** {@return the proof modules to check} */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getModules();

    /**
     * Returns the canonical proof targets relative to the canonical source root.
     *
     * @return the selected proof paths, sorted for fingerprinting
     * @throws IOException if a canonical path cannot be resolved
     */
    @Input
    public List<String> getSelectedModulePaths() throws IOException {
        var sources = getSourceDirectory().get().getAsFile().getCanonicalFile().toPath();
        return canonicalModules(sources).stream()
                .map(path -> sources.relativize(path).toString())
                .sorted()
                .toList();
    }

    /** {@return the executable and arguments that precede the generated TLAPS options} */
    @Input
    public abstract ListProperty<String> getCommandLine();

    /** {@return the resolved TLAPS archive, absent for local launchers or empty source sets} */
    @InputFile
    @Optional
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getToolFile();

    /** {@return the selected TLAPS release tag} */
    @Input
    @Optional
    public abstract Property<String> getToolVersion();

    /** {@return the repository base URL used for archive checksum lookup} */
    @Input
    public abstract Property<String> getDownloadBaseUrl();

    /** {@return an optional expected archive digest} */
    @Input
    @Optional
    public abstract Property<String> getToolSha256();

    /** {@return the digest paired with the resolved GitHub release asset ID} */
    @Input
    @Optional
    public abstract Property<String> getResolvedToolSha256();

    /** {@return whether network checksum lookup is disabled} */
    @Input
    public abstract Property<Boolean> getOffline();

    /** {@return the cache for verified TLAPS installations, retained when reports are restored} */
    @Internal
    public abstract DirectoryProperty getToolDirectory();

    /** {@return the report root for proof logs and TLAPS auxiliary files} */
    @OutputDirectory
    public abstract DirectoryProperty getReportDirectory();

    /** {@return Gradle's process execution service} */
    @Inject
    protected abstract ExecOperations getExecOperations();

    /** {@return Gradle's file system service} */
    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    /** {@return Gradle's injected archive service} */
    @Inject
    protected abstract ArchiveOperations getArchiveOperations();

    private boolean canReuseResults() {
        return getCommandLine().get().isEmpty() && !isSmtSolverOverridden();
    }

    private boolean canReuseExistingOutputs() {
        if (!canReuseResults()) return false;
        var source = getSourceDirectory().get().getAsFile();
        try {
            validateOutputPath(
                    source.toPath(),
                    source.getCanonicalFile().toPath(),
                    getReportDirectory().get().getAsFile().toPath());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return true;
    }

    private static void validateOutputPath(Path sourcePath, Path sources, Path reports) throws IOException {
        if (Files.isSymbolicLink(reports)) {
            throw new GradleException("reportDirectory must not be a symbolic link");
        }
        var canonicalReports = reports.toFile().getCanonicalFile().toPath();
        if (passesThroughDirectory(sourcePath, canonicalReports) || passesThroughDirectory(reports, sources)) {
            throw new GradleException("sourceDirectory and reportDirectory must not overlap");
        }
    }

    private static boolean passesThroughDirectory(Path path, Path directory) throws IOException {
        // Cleanup can remove an ancestor symlink even when its target is outside the other root.
        for (var current = path.toAbsolutePath(); current != null; current = current.getParent()) {
            if (current.toFile().getCanonicalFile().toPath().startsWith(directory)) return true;
        }
        return false;
    }

    private List<Path> canonicalModules(Path sources) throws IOException {
        var modules = new ArrayList<Path>();
        for (var module : getModules().getFiles().stream().sorted().toList()) {
            var path = module.getCanonicalFile().toPath();
            if (!path.startsWith(sources) || path.equals(sources)) {
                throw new GradleException("TLAPS module is outside sourceDirectory: " + module);
            }
            modules.add(path);
        }
        return modules;
    }

    /**
     * Checks each module in strict mode and fails the task if any check fails.
     *
     * @throws IOException if provisioning or report files cannot be written or read
     */
    @TaskAction
    public void prove() throws IOException {
        var sourcePath = getSourceDirectory().get().getAsFile().toPath();
        var sources = sourcePath.toFile().getCanonicalFile().toPath();
        var reportFile = getReportDirectory().get().getAsFile();
        var reports = reportFile.toPath();
        validateOutputPath(sourcePath, sources, reports);
        var modules = canonicalModules(sources);
        var launcher = getCommandLine().get();
        if (launcher.isEmpty()) {
            launcher = List.of(TlapsDistribution.forHost()
                    .provision(
                            getToolFile().get().getAsFile().toPath(),
                            getToolVersion().get(),
                            getToolDirectory().get().getAsFile().toPath(),
                            getDownloadBaseUrl().get(),
                            getResolvedToolSha256().orElse(getToolSha256()).getOrNull(),
                            getOffline().get(),
                            getArchiveOperations(),
                            getFileSystemOperations(),
                            getLogger())
                    .toString());
        }
        if (launcher.get(0).isBlank()) {
            throw new GradleException("tlapsCommandLine must start with the TLAPS executable");
        }
        getFileSystemOperations().delete(spec -> spec.delete(reports));
        var legacy = TlapsDistribution.isLegacy(getToolVersion().getOrElse(TlapsDistribution.VERSION));
        var proofSources = legacy ? reports.resolve("sources") : sources;
        var moduleReports = legacy ? reports.resolve("modules") : reports;
        if (legacy) {
            getFileSystemOperations()
                    .copy(copy -> copy.from(sources).include("**/*.tla").into(proofSources));
        }
        int failures = 0;
        for (var path : modules) {
            var relative = sources.relativize(path);
            var report = moduleReports.resolve(relative);
            var log = report.resolve("verification.log");
            Files.createDirectories(report);
            var command = new ArrayList<>(launcher);
            command.add("--strict");
            command.add("--cache-dir");
            command.add(report.resolve("cache").toString());
            command.add(path.toString());
            int status;
            try {
                if (legacy) {
                    status = LegacyTlaps.prove(
                            LegacyTlaps.resolveLauncher(launcher, path.getParent(), sources, proofSources),
                            proofSources.resolve(relative),
                            report,
                            getExecOperations(),
                            log);
                } else {
                    status = VerifierProcess.execute(getExecOperations(), command, path.getParent(), log);
                }
            } catch (GradleException failure) {
                throw new GradleException(
                        "Could not launch TLAPS. Configure tlapsCommandLine to use a local TLAPS installation.",
                        failure);
            }
            if (status != 0) {
                failures++;
                getLogger().error("{} failed TLAPS proof checking (exit {}). See {}", relative, status, log);
                getLogger().error(Files.readString(log));
            }
        }
        if (failures > 0) {
            throw new GradleException(failures + " module(s) failed TLAPS proof checking. See " + reports);
        }
        getLogger().lifecycle("TLAPS reports are in {}", reports);
    }
}
