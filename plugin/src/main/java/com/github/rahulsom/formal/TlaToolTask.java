package com.github.rahulsom.formal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.process.ExecOperations;
import org.gradle.work.DisableCachingByDefault;

/** Runs Quint tests or Apalache bounded model checking on selected modules. */
@DisableCachingByDefault(because = "Native verifiers can depend on external modules, configuration, and environment")
public abstract class TlaToolTask extends DefaultTask {
    /** Creates a task that checks models again on each invocation. */
    public TlaToolTask() {
        getOutputs().upToDateWhen(task -> false);
    }

    /** {@return the verifier name, quint or apalache} */
    @Input
    public abstract Property<String> getTool();

    /** {@return the source root shared with TLC and TLAPS} */
    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    /** {@return all source files, including imported helpers and configurations} */
    @InputFiles
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public FileTree getSourceFiles() {
        return getSourceDirectory().getAsFileTree();
    }

    /** {@return the selected root modules} */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getModules();

    /** {@return a local executable and optional argument prefix, bypassing provisioning} */
    @Input
    public abstract ListProperty<String> getCommandLine();

    /** {@return the subcommand and options passed before each module path} */
    @Input
    public abstract ListProperty<String> getArguments();

    /** {@return the Java launcher used by managed Apalache, absent for Quint and local launchers} */
    @Nested
    @Optional
    public abstract Property<JavaLauncher> getJavaLauncher();

    /** {@return the resolved tool distribution, absent for local launchers or empty source sets} */
    @InputFile
    @Optional
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getToolFile();

    /** {@return the resolved release version} */
    @Input
    public abstract Property<String> getToolVersion();

    /** {@return the expected distribution SHA-256 digest} */
    @Input
    @Optional
    public abstract Property<String> getToolSha256();

    /** {@return the repository base URL for checksum lookup} */
    @Input
    public abstract Property<String> getDownloadBaseUrl();

    /** {@return whether network checksum lookup is disabled} */
    @Input
    public abstract Property<Boolean> getOffline();

    /** {@return the directory for managed tool installations} */
    @Internal
    public abstract DirectoryProperty getToolDirectory();

    /** {@return the directory containing source-relative module reports} */
    @OutputDirectory
    public abstract DirectoryProperty getReportDirectory();

    /** {@return Gradle's process execution service} */
    @Inject
    protected abstract ExecOperations getExecOperations();

    /** {@return Gradle's archive service} */
    @Inject
    protected abstract ArchiveOperations getArchiveOperations();

    /** {@return Gradle's file operations service} */
    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    /**
     * Runs every selected module and reports any nonzero exit status as a verification failure.
     * @throws IOException if a distribution or report cannot be read or written
     */
    @TaskAction
    public void verify() throws IOException {
        var source = getSourceDirectory().get().getAsFile().toPath();
        var sources = source.toRealPath();
        var reports = getReportDirectory().get().getAsFile().toPath();
        validateSeparate(source, reports);
        var modules = new ArrayList<Path>();
        for (var file : getModules().getFiles().stream().sorted().toList()) {
            var module = file.toPath().toRealPath();
            if (!module.startsWith(sources) || module.equals(sources))
                throw new GradleException("Module is outside sourceDirectory: " + file);
            modules.add(module);
        }
        var name = getTool().get();
        var launcher = getCommandLine().get();
        if (launcher.isEmpty()) {
            var tools = getToolDirectory().get().getAsFile().toPath();
            validateSeparate(source, tools);
            validateSeparate(reports, tools);
            var distribution = name.equals("quint") ? TlaToolDistribution.quint() : TlaToolDistribution.apalache();
            launcher = distribution.provision(
                    getToolFile().get().getAsFile().toPath(),
                    getToolVersion().get(),
                    getToolSha256().getOrNull(),
                    getDownloadBaseUrl().get(),
                    getOffline().get(),
                    tools,
                    name.equals("apalache")
                            ? getJavaLauncher()
                                    .get()
                                    .getExecutablePath()
                                    .getAsFile()
                                    .toPath()
                            : null,
                    getArchiveOperations(),
                    getFileSystemOperations());
        }
        if (launcher.get(0).isBlank()) throw new GradleException(name + "CommandLine must start with an executable");
        getFileSystemOperations().delete(spec -> spec.delete(reports));
        int failures = 0;
        for (var module : modules) {
            var relative = sources.relativize(module);
            var report = reports.resolve(relative);
            Files.createDirectories(report);
            var log = report.resolve("verification.log");
            var command = new ArrayList<>(launcher);
            command.addAll(getArguments().get());
            if (name.equals("apalache")) command.add("--out-dir=" + report);
            command.add(module.toString());
            int status;
            try {
                status = VerifierProcess.execute(getExecOperations(), command, module.getParent(), log);
            } catch (GradleException failure) {
                throw new GradleException(
                        "Could not launch " + name + ". Configure tlaplus." + name
                                + "CommandLine for a local installation. See " + log,
                        failure);
            }
            if (status != 0) {
                failures++;
                getLogger().error("{} failed {} (exit {}). See {}", relative, name, status, log);
                getLogger().error(Files.readString(log));
            }
        }
        if (failures > 0)
            throw new GradleException(failures + " module(s) failed " + name + " verification. See " + reports);
        getLogger().lifecycle("{} reports are in {}", name, reports);
    }

    private static void validateSeparate(Path source, Path output) throws IOException {
        if (Files.isSymbolicLink(output)) throw new GradleException("Output directory must not be a symbolic link");
        var canonicalSource = source.toFile().getCanonicalFile().toPath();
        var canonicalOutput = output.toFile().getCanonicalFile().toPath();
        if (passesThrough(source, canonicalOutput) || passesThrough(output, canonicalSource)) {
            throw new GradleException("sourceDirectory, reportDirectory, and toolDirectory must not overlap");
        }
    }

    private static boolean passesThrough(Path path, Path directory) throws IOException {
        for (var current = path.toAbsolutePath(); current != null; current = current.getParent()) {
            if (current.toFile().getCanonicalFile().toPath().startsWith(directory)) return true;
        }
        return false;
    }
}
