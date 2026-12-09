package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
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
import org.gradle.work.DisableCachingByDefault;

/**
 * Runs a verifier for each selected specification and captures output in per-specification reports.
 * Language plugins supply the task's conventions and always rerun verification when sources are present.
 * Each process runs in its specification's directory; nonzero exits fail the task after all specifications run.
 */
@DisableCachingByDefault(because = "Verification runs external tools")
public abstract class VerificationTask extends DefaultTask {
    private static final Pattern MAJOR_MINOR_VERSION = Pattern.compile("^(\\d+)\\.(\\d+)");

    /** Selects the launcher provisioning and generated arguments for a verification language. */
    public enum Tool {
        /** Checks Allium specifications with the Allium CLI. */
        ALLIUM,
        /** Checks TLA+ models by pairing each configuration with its sibling module. */
        TLC,
        /** Executes the commands declared in an Alloy model. */
        ALLOY
    }

    /** Creates a task whose managed properties and services are supplied by Gradle. */
    public VerificationTask() {}

    /**
     * Selects how the task launches the verifier and constructs its arguments.
     *
     * @return the verifier kind supplied by the language plugin
     */
    @Input
    public abstract Property<Tool> getTool();

    /**
     * Returns the executable and argument prefix to use instead of a resolved distribution.
     * The language plugin connects this to {@link VerificationExtension#getCommandLine()}.
     *
     * @return the launcher prefix, or an empty list to provision the configured tool
     */
    @Input
    public abstract ListProperty<String> getCommandLine();

    /**
     * Controls whether provisioning may retrieve an Allium checksum over the network.
     * The language plugin sets this from Gradle's offline flag.
     * Cached verified launchers and file mirrors remain usable offline.
     *
     * @return whether the build is offline
     */
    @Input
    public abstract Property<Boolean> getOffline();

    /**
     * Returns the checksum repository used when provisioning Allium.
     * Other verifiers and custom launchers do not use this property.
     *
     * @return the optional base URL configured by {@link AlliumExtension#getDownloadBaseUrl()}
     */
    @Input
    @Optional
    public abstract Property<String> getDownloadBaseUrl();

    /**
     * Returns the single archive or JAR resolved from the language's tool configuration.
     * This is unset when using a custom launcher or when no runnable sources require a distribution.
     *
     * @return the optional verifier distribution file
     */
    @InputFile
    @Optional
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getToolFile();

    /**
     * Returns the resolved module version used for Allium provisioning and TLC argument compatibility.
     * File dependencies supply an empty version; Allium provisioning requires a release version.
     *
     * @return the optional version associated with the resolved tool file
     */
    @Input
    @Optional
    public abstract Property<String> getToolVersion();

    /**
     * Returns the local cache for checksum-verified, extracted Allium launchers.
     * Defaults to {@code build/tools/<language>}; the cache is reusable across verification runs.
     *
     * @return the provisioned tool directory
     */
    @Internal
    public abstract DirectoryProperty getToolDirectory();

    /**
     * Returns the root used to preserve source-relative paths in reports.
     * The language plugin connects this to {@link VerificationExtension#getSourceDirectory()}.
     *
     * @return the specification source root
     */
    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    /**
     * Returns files selected by the extension's language, include, and exclude patterns.
     * An empty collection skips the task; TLC configurations require a same-named sibling {@code .tla} file.
     *
     * @return the specification files to verify
     */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSpecifications();

    /**
     * Returns the report root, which is cleared before each verification run.
     * Defaults to {@code build/reports/<language>}; each source-relative specification path becomes
     * a directory containing {@code verification.log} and any verifier-specific results or state files.
     *
     * @return the verification report directory
     */
    @OutputDirectory
    public abstract DirectoryProperty getReportDirectory();

    /**
     * Provides process execution without retaining a project reference during task execution.
     *
     * @return Gradle's injected process execution service
     */
    @Inject
    protected abstract ExecOperations getExecOperations();

    /**
     * Provides report cleanup compatible with Gradle's configuration cache.
     *
     * @return Gradle's injected file system service
     */
    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    /**
     * Provides archive access when provisioning a native Allium launcher.
     *
     * @return Gradle's injected archive service
     */
    @Inject
    protected abstract ArchiveOperations getArchiveOperations();

    /**
     * Verifies specifications in sorted order and records each process's combined output.
     * Missing TLC modules count as failures without launching TLC for those configurations.
     *
     * @throws IOException if provisioning or report file operations fail
     * @throws GradleException if provisioning fails or any specification fails verification
     */
    @TaskAction
    public void verify() throws IOException {
        Path sourceDirectory = getSourceDirectory().get().getAsFile().toPath();
        File reportDirectory = getReportDirectory().get().getAsFile();
        getFileSystemOperations().delete(spec -> spec.delete(reportDirectory));
        var specifications = getSpecifications().getFiles().stream().sorted().toList();
        Tool tool = getTool().get();
        var configuredCommand = getCommandLine().get();
        boolean hasRunnableSpecification = specifications.stream()
                .anyMatch(file -> tool != Tool.TLC || tlcModuleFor(file).isFile());
        var launcher =
                configuredCommand.isEmpty() && hasRunnableSpecification ? provisionCommand(tool) : configuredCommand;
        boolean disableTraceFiles = tool == Tool.TLC
                && (!configuredCommand.isEmpty()
                        || usesTlcTraceOptions(getToolVersion().getOrElse("")));
        int failures = 0;

        for (File specification : specifications) {
            Path relative = sourceDirectory.relativize(specification.toPath());
            Path report = reportDirectory.toPath().resolve(relative);
            Path log = report.resolve("verification.log");
            Files.createDirectories(log.getParent());
            int status = runVerifier(tool, launcher, disableTraceFiles, specification.toPath(), report, log);
            if (status == 0) {
                getLogger().info("{} passed. See {}", relative, log);
            } else {
                failures++;
                getLogger().error("{} failed (exit {}). See {}", relative, status, log);
            }
        }

        if (failures > 0) {
            throw new GradleException(failures + " specification(s) failed. See " + reportDirectory);
        }
        getLogger().lifecycle("Verification reports are in {}", reportDirectory);
    }

    private int runVerifier(
            Tool tool, List<String> launcher, boolean disableTraceFiles, Path specification, Path report, Path log)
            throws IOException {
        if (tool == Tool.TLC) {
            File moduleFile = tlcModuleFor(specification.toFile());
            if (!moduleFile.isFile()) {
                Files.writeString(
                        log,
                        "Missing TLA+ module " + moduleFile.getName() + System.lineSeparator(),
                        StandardCharsets.UTF_8);
                return 1;
            }
        }

        var command = new ArrayList<>(launcher);
        command.addAll(verificationArguments(tool, specification, report, disableTraceFiles));

        try (var output = Files.newOutputStream(log)) {
            // Gradle closes stdout and stderr separately. Keep the shared log open until both finish.
            var sharedLog = new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    output.write(value);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    output.write(bytes, offset, length);
                }
            };
            return getExecOperations()
                    .exec(spec -> {
                        spec.workingDir(specification.getParent());
                        spec.commandLine(command);
                        spec.getEnvironment().remove(AlliumDistribution.GITHUB_TOKEN_ENV);
                        spec.setStandardOutput(sharedLog);
                        spec.setErrorOutput(sharedLog);
                        spec.setIgnoreExitValue(true);
                    })
                    .getExitValue();
        }
    }

    static List<String> verificationArguments(Tool tool, Path specification, Path report, boolean disableTraceFiles) {
        return switch (tool) {
            case ALLIUM -> List.of(specification.toString());
            case ALLOY -> List.of("-o", report.resolve("results").toString(), specification.toString());
            case TLC -> {
                var arguments = new ArrayList<String>();
                if (disableTraceFiles) {
                    arguments.addAll(List.of("-noGenerateSpecTE", "-noGenerateSpecTEBin"));
                }
                arguments.addAll(List.of(
                        "-metadir",
                        report.resolve("states").toString(),
                        "-config",
                        specification.getFileName().toString(),
                        tlcModuleFor(specification.toFile()).getName()));
                yield arguments;
            }
        };
    }

    static boolean usesTlcTraceOptions(String version) {
        var parts = MAJOR_MINOR_VERSION.matcher(version);
        return parts.find()
                && (Integer.parseInt(parts.group(1)) > 1
                        || Integer.parseInt(parts.group(1)) == 1 && Integer.parseInt(parts.group(2)) >= 8);
    }

    static File tlcModuleFor(File configuration) {
        String name = configuration.getName();
        return new File(configuration.getParentFile(), name.substring(0, name.lastIndexOf('.')) + ".tla");
    }

    private List<String> provisionCommand(Tool tool) throws IOException {
        Path distribution = getToolFile().get().getAsFile().toPath();
        if (tool == Tool.ALLIUM) {
            Path launcher = AlliumDistribution.forHost()
                    .provision(
                            distribution,
                            getToolVersion().get(),
                            getToolDirectory().get().getAsFile().toPath(),
                            getDownloadBaseUrl().get(),
                            getOffline().get(),
                            getArchiveOperations(),
                            getLogger());
            return List.of(launcher.toString(), "check");
        }
        String java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java")
                .toString();
        String jar = distribution.toString();
        return tool == Tool.ALLOY ? List.of(java, "-jar", jar, "exec") : List.of(java, "-jar", jar);
    }
}
