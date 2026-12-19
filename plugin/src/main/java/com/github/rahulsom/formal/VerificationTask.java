package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.AlliumCli;
import io.github.rahulsom.formal.support.AlliumVerifier;
import io.github.rahulsom.formal.support.TlcStates;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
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
import org.gradle.api.tasks.Classpath;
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
    public VerificationTask() {
        getJvmArguments().convention(List.of("-Xmx512m"));
        getArguments().convention(List.of());
        getExportStates().convention(false);
        getExportCounterexamples().convention(false);
        getRequireExpectations().convention(false);
        getAlliumCommands().convention(List.of("check"));
        getVerifyAlliumSnapshots().convention(true);
        try {
            getRunnerClasspath()
                    .from(new File(VerificationTask.class
                            .getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .toURI()));
        } catch (URISyntaxException e) {
            throw new GradleException("Cannot locate verifier runner", e);
        }
    }

    /**
     * Optional SHA-256 pin for the resolved distribution.
     *
     * @return optional SHA-256 pin for the resolved distribution
     */
    @Input
    @Optional
    public abstract Property<String> getToolSha256();

    /**
     * Arguments for forked Java processes.
     *
     * @return arguments for forked Java processes
     */
    @Input
    public abstract ListProperty<String> getJvmArguments();

    /**
     * Additional TLC arguments.
     *
     * @return additional TLC arguments
     */
    @Input
    public abstract ListProperty<String> getArguments();

    /**
     * Whether to export conformance data from finite verifier models.
     *
     * @return whether to export conformance data from finite verifier models
     */
    @Input
    public abstract Property<Boolean> getExportStates();

    /**
     * Whether to export the ordered witness from each expected TLC counterexample.
     *
     * @return whether to export expected counterexamples
     */
    @Input
    public abstract Property<Boolean> getExportCounterexamples();

    /**
     * Whether every Alloy command must declare an expectation.
     *
     * @return whether every Alloy command must declare an expectation
     */
    @Input
    public abstract Property<Boolean> getRequireExpectations();

    /**
     * Allium commands to execute and validate.
     *
     * @return Allium commands to execute and validate
     */
    @Input
    public abstract ListProperty<String> getAlliumCommands();

    /**
     * Whether sibling Allium export plans are checked when state exports are disabled.
     *
     * @return whether to verify finite snapshots and mutations independently of exports
     */
    @Input
    public abstract Property<Boolean> getVerifyAlliumSnapshots();

    /**
     * The optional directory containing generated conformance data.
     *
     * @return the optional directory containing generated conformance data
     */
    @OutputDirectory
    @Optional
    public abstract DirectoryProperty getExportDirectory();

    /**
     * All model dependencies, including imported modules and export plans.
     *
     * @return all model dependencies, including imported modules and export plans
     */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getModelFiles();

    /**
     * The plugin's isolated Alloy runner code.
     *
     * @return the plugin's isolated Alloy runner code
     */
    @Classpath
    public abstract ConfigurableFileCollection getRunnerClasspath();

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
        var managed = getCommandLine().get().isEmpty();
        if (getExportCounterexamples().get() && (!managed || getTool().get() != Tool.TLC)) {
            throw new GradleException("Counterexample exports require the built-in TLC launcher");
        }
        var exporting = managed
                && (getExportStates().get() || getExportCounterexamples().get());
        var exportDirectory = managed ? getExportDirectory().getOrNull() : null;
        var exports =
                exportDirectory == null ? null : exportDirectory.getAsFile().toPath();
        if (exporting && exports == null)
            throw new GradleException("exportDirectory must be configured when exports are enabled");
        var reports = getReportDirectory().get().getAsFile().toPath();
        if (Files.isSymbolicLink(reports)) throw new GradleException("reportDirectory must not be a symbolic link");
        if (managed && exports != null) {
            if (Files.isSymbolicLink(exports))
                throw new GradleException("exportDirectory must not be a symbolic link for built-in verification");
            var exportPath = exports.toFile().getCanonicalFile().toPath();
            var reportPath = reports.toFile().getCanonicalFile().toPath();
            if (passesThroughDirectory(exports, reportPath) || passesThroughDirectory(reports, exportPath))
                throw new GradleException(
                        "reportDirectory and exportDirectory must not overlap for built-in verification");
            getFileSystemOperations().delete(spec -> spec.delete(exports));
        }
        Path staged = null;
        try {
            if (exporting) {
                Files.createDirectories(exports.toAbsolutePath().getParent());
                staged = Files.createTempDirectory(exports.toAbsolutePath().getParent(), "exports-");
            }
            verifyBatch(staged == null ? exports : staged);
            if (exporting) Files.move(staged, exports, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            if (staged != null) {
                var temporary = staged;
                getFileSystemOperations().delete(spec -> spec.delete(temporary));
            }
        }
    }

    private static boolean passesThroughDirectory(Path path, Path directory) throws IOException {
        // Cleanup can remove a parent symlink even when the final output resolves outside that directory.
        for (var current = path.toAbsolutePath(); current != null; current = current.getParent()) {
            if (current.toFile().getCanonicalFile().toPath().startsWith(directory)) return true;
        }
        return false;
    }

    private void verifyBatch(Path exportRoot) throws IOException {
        var sourceDirectory = getSourceDirectory().get().getAsFile().toPath();
        var reportDirectory = getReportDirectory().get().getAsFile();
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
            int status;
            try {
                status =
                        runVerifier(tool, launcher, disableTraceFiles, specification.toPath(), report, log, exportRoot);
            } catch (GradleException | IllegalArgumentException failure) {
                if (Thread.currentThread().isInterrupted() || interrupted(failure)) throw failure;
                Files.writeString(
                        log,
                        failure.toString() + System.lineSeparator(),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
                status = 1;
            }
            if (status == 0) {
                getLogger().info("{} passed. See {}", relative, log);
            } else {
                failures++;
                getLogger().error("{} failed (exit {}). See {}", relative, status, log);
                if (Files.isRegularFile(log)) getLogger().error(Files.readString(log));
            }
        }

        if (failures > 0) {
            throw new GradleException(failures + " specification(s) failed. See " + reportDirectory);
        }
        getLogger().lifecycle("Verification reports are in {}", reportDirectory);
    }

    private int runVerifier(
            Tool tool,
            List<String> launcher,
            boolean disableTraceFiles,
            Path specification,
            Path report,
            Path log,
            Path exportRoot)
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

        if (getCommandLine().get().isEmpty() && tool == Tool.ALLIUM) {
            Files.writeString(log, "");
            var failed = false;
            var commands = new ArrayList<>(getAlliumCommands().get());
            var name = specification.getFileName().toString().replaceFirst("[.]allium$", "");
            var finite = Files.isRegularFile(specification.resolveSibling(name + ".export"));
            var evaluateSnapshots = finite
                    && (getVerifyAlliumSnapshots().get() || getExportStates().get());
            if (getExportStates().get() && !finite)
                throw new GradleException("Allium state export requires a sibling .export plan: " + specification);
            if (commands.isEmpty()) throw new GradleException("At least one Allium command is required");
            if (evaluateSnapshots && !commands.contains("parse")) commands.add("parse");
            for (var action : commands) {
                if (!List.of("check", "analyse", "plan", "parse").contains(action))
                    throw new GradleException("Unsupported Allium command: " + action);
                var command = new ArrayList<>(launcher.subList(0, launcher.size() - 1));
                command.addAll(List.of(action, specification.toString()));
                var output = action.equals("check") ? log : report.resolve(action + ".json");
                var status = execute(command, specification.getParent(), output);
                try {
                    AlliumCli.readReport(output, status);
                } catch (IOException e) {
                    getLogger().error(e.getMessage());
                    failed = true;
                }
            }
            if (!failed && evaluateSnapshots) {
                var relative = getSourceDirectory().get().getAsFile().toPath().relativize(specification);
                var output = getExportStates().get()
                        ? exportRoot.resolve(relative.resolveSibling(name + ".states.tsv"))
                        : report.resolve(name + ".states.tsv");
                try {
                    var count = AlliumVerifier.verify(
                            Path.of(launcher.get(0)),
                            specification,
                            AlliumCli.readReport(report.resolve("parse.json"), 0),
                            report,
                            output);
                    Files.writeString(
                            log,
                            "\nFinite snapshots checked: " + count + "; named mutations verified.\n",
                            StandardOpenOption.APPEND);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Allium verification interrupted", e);
                } catch (IOException | IllegalArgumentException | IllegalStateException e) {
                    Files.writeString(log, "\n" + e.getMessage(), StandardOpenOption.APPEND);
                    getLogger().error(e.getMessage());
                    failed = true;
                }
            }
            return failed ? 1 : 0;
        }

        if (getCommandLine().get().isEmpty() && tool == Tool.TLC) {
            var scenario = TlcScenario.from(specification);
            boolean exportTrace = getExportCounterexamples().get()
                    && !scenario.expectedViolation().isEmpty();
            var command = new ArrayList<>(launcher);
            var arguments = getArguments().get();
            if (exportTrace) {
                scenario.requireUnaliasedTrace();
                for (var option : List.of("-continue", "-dfid", "-difftrace", "-terse", "-view")) {
                    if (arguments.contains(option)) {
                        throw new GradleException("TLC counterexample exports require full traces without " + option);
                    }
                }
                if (!arguments.contains("-tool")) command.add("-tool");
            }
            command.addAll(arguments);
            if (disableTraceFiles) command.addAll(List.of("-noGenerateSpecTE", "-noGenerateSpecTEBin"));
            command.addAll(
                    List.of("-metadir", report.resolve("states").toString(), "-config", specification.toString()));
            if (getExportStates().get()
                    && specification.equals(scenario.module()
                            .resolveSibling(
                                    scenario.module().getFileName().toString().replace(".tla", ".cfg")))) {
                var relativeModule =
                        getSourceDirectory().get().getAsFile().toPath().relativize(scenario.module());
                var dump = TlcStates.dumpPrefix(exportRoot, relativeModule);
                Files.createDirectories(dump.getParent());
                command.addAll(List.of("-dump", dump.toString()));
            }
            command.add(scenario.module().getFileName().toString());
            var status = execute(command, scenario.module().getParent(), log);
            var output = Files.readString(log);
            if (!scenario.accepts(status, output)) return 1;
            if (exportTrace) {
                var relative = getSourceDirectory().get().getAsFile().toPath().relativize(specification);
                var trace = TlcStates.counterexamplePath(exportRoot, relative);
                Files.createDirectories(trace.getParent());
                Files.writeString(trace, TlcCounterexample.dump(output, scenario.expectedViolation()));
            }
            return 0;
        }

        if (getCommandLine().get().isEmpty()
                && tool == Tool.ALLOY
                && (getRequireExpectations().get() || getExportStates().get())) {
            var command = new ArrayList<>(launcher);
            var source = getSourceDirectory().get().getAsFile().toPath();
            var relative = source.relativize(specification).getParent();
            var destination = exportRoot;
            if (relative != null) destination = destination.resolve(relative);
            command.addAll(List.of(
                    source.toString(),
                    report.toString(),
                    destination.toString(),
                    specification.toString(),
                    getExportStates().get().toString()));
            return execute(command, specification.getParent(), log);
        }

        var command = new ArrayList<>(launcher);
        command.addAll(verificationArguments(tool, specification, report, disableTraceFiles));

        return execute(command, specification.getParent(), log);
    }

    private static boolean interrupted(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException || cause instanceof InterruptedIOException) {
                Thread.currentThread().interrupt();
                return true;
            }
        }
        return false;
    }

    private int execute(List<String> command, Path workingDirectory, Path log) throws IOException {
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
                        spec.workingDir(workingDirectory);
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
        return TlcScenario.moduleFor(configuration);
    }

    private List<String> provisionCommand(Tool tool) throws IOException {
        Path distribution = getToolFile().get().getAsFile().toPath();
        if (getToolSha256().isPresent()) {
            try {
                var actual = HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(distribution)));
                if (!actual.equalsIgnoreCase(getToolSha256().get()))
                    throw new GradleException("Verifier checksum mismatch: expected "
                            + getToolSha256().get() + ", got " + actual);
            } catch (NoSuchAlgorithmException e) {
                throw new GradleException("SHA-256 unavailable", e);
            }
        }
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
        var command = new ArrayList<String>();
        command.add(java);
        command.addAll(getJvmArguments().get());
        if (tool == Tool.ALLOY
                && (getRequireExpectations().get() || getExportStates().get())) {
            command.addAll(List.of(
                    "-cp", jar + File.pathSeparator + getRunnerClasspath().getAsPath(), AlloyVerifier.class.getName()));
        } else {
            command.addAll(List.of("-jar", jar));
            if (tool == Tool.ALLOY) command.add("exec");
        }
        return command;
    }
}
