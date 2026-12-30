package com.github.rahulsom.formal;

import com.fasterxml.jackson.core.JsonFactory;
import io.github.rahulsom.formal.support.AlliumCli;
import io.github.rahulsom.formal.support.AlliumVerifier;
import io.github.rahulsom.formal.support.ModelDirectives;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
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
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
import org.gradle.api.tasks.CacheableTask;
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
import org.gradle.internal.logging.progress.ProgressLogger;
import org.gradle.internal.logging.progress.ProgressLoggerFactory;
import org.gradle.process.ExecOperations;
import org.gradle.workers.WorkerExecutionException;
import org.gradle.workers.WorkerExecutor;

/**
 * Runs a verifier for each selected specification and captures output in per-specification reports.
 * Each process runs in its specification's directory; nonzero exits fail the task after all specifications run.
 */
@CacheableTask
public abstract class VerificationTask extends DefaultTask {
    private static final Pattern JVM_MEMORY_OPTION = Pattern.compile("-Xm[sx][0-9]+[kKmMgG]?");
    private static final Pattern MAJOR_MINOR_VERSION = Pattern.compile("^(\\d+)\\.(\\d+)");

    /** Selects the launcher provisioning and generated arguments for a verification language. */
    public enum Tool {
        /** Checks Allium specifications with the Allium CLI. */
        ALLIUM,
        /** Checks TLA+ models by pairing each configuration with its sibling module. */
        TLC,
        /** Executes the commands declared in an Alloy model. */
        ALLOY,
        /** Checks Lean source files with the Lean executable. */
        LEAN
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
        getOutputs().upToDateWhen(task -> ((VerificationTask) task).canReuseExistingOutputs());
        getOutputs()
                .doNotCacheIf(
                        "The verifier can use undeclared inputs", task -> !((VerificationTask) task).canReuseResults());
        try {
            for (var runner : List.of(VerificationTask.class, ModelDirectives.class, JsonFactory.class)) {
                getRunnerClasspath()
                        .from(new File(runner.getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI()));
            }
        } catch (URISyntaxException e) {
            throw new GradleException("Cannot locate verifier runner", e);
        }
    }

    private boolean canReuseExistingOutputs() {
        if (!canReuseResults()) return false;
        // Gradle can restore outputs without entering the task action.
        try {
            validateOutputPaths(reportPath(), exportPath());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return true;
    }

    private boolean canReuseResults() {
        if (!getCommandLine().get().isEmpty()) return false;
        if (getTool().get() == Tool.LEAN) return false;
        if (getTool().get() == Tool.ALLIUM) return true;
        if (isJvmOptionsInjected()
                || !getJvmArguments().get().stream().allMatch(JVM_MEMORY_OPTION.asMatchPredicate())) {
            return false;
        }
        return getTool().get() != Tool.TLC
                || usesSelfContainedTlcArguments(getArguments().get()) && !isUsingExternalTlcModules();
    }

    private static boolean usesSelfContainedTlcArguments(List<String> arguments) {
        for (int index = 0; index < arguments.size(); index++) {
            var option = arguments.get(index);
            if (List.of("-tool", "-deadlock", "-nowarning", "-difftrace", "-terse", "-view")
                    .contains(option)) continue;
            // Options such as -recover, -config and -dump can access files outside the task's inputs or outputs.
            if (!List.of("-workers", "-seed", "-fp", "-fpmem", "-coverage", "-checkpoint", "-dfid")
                            .contains(option)
                    || ++index == arguments.size()
                    || !arguments.get(index).matches("[0-9]+([.][0-9]+)?|auto")) {
                return false;
            }
        }
        return true;
    }

    /** {@return the platform and Java runtime used by the managed verifiers} */
    @Input
    public List<String> getVerifierRuntime() {
        return VerifierProcess.runtimeIdentity();
    }

    /** {@return whether a Java verifier inherits JVM launcher options from the environment} */
    @Input
    public boolean isJvmOptionsInjected() {
        return getTool().get() != Tool.ALLIUM
                && getTool().get() != Tool.LEAN
                && VerifierProcess.hasInjectedJvmOptions();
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

    /** {@return selected specification paths relative to the source root, including their containing directories} */
    @Input
    public List<String> getSelectedSpecificationPaths() {
        return VerifierSources.relativePaths(getSourceDirectory().get(), getSpecifications());
    }

    /** {@return whether a managed TLC configuration resolves a module outside the tracked source tree} */
    @Input
    public boolean isUsingExternalTlcModules() {
        if (getTool().get() != Tool.TLC || !getCommandLine().get().isEmpty()) return false;
        try {
            var source =
                    getSourceDirectory().get().getAsFile().getCanonicalFile().toPath();
            for (var configuration : getSpecifications().getFiles()) {
                if (!tlcModuleFor(configuration).getCanonicalFile().toPath().startsWith(source)) return true;
            }
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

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

    /** {@return Gradle's renderer for live task status} */
    @Inject
    protected abstract ProgressLoggerFactory getProgressLoggerFactory();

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
        var exports = managed ? exportPath() : null;
        if (exporting && exports == null)
            throw new GradleException("exportDirectory must be configured when exports are enabled");
        validateOutputPaths(reportPath(), exports);
        if (exports != null) getFileSystemOperations().delete(spec -> spec.delete(exports));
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

    private Path reportPath() {
        return getReportDirectory().get().getAsFile().toPath();
    }

    private Path exportPath() {
        var directory = getExportDirectory().getOrNull();
        return directory == null ? null : directory.getAsFile().toPath();
    }

    private static void validateOutputPaths(Path reports, Path exports) throws IOException {
        if (Files.isSymbolicLink(reports)) throw new GradleException("reportDirectory must not be a symbolic link");
        if (exports == null) return;
        if (Files.isSymbolicLink(exports))
            throw new GradleException("exportDirectory must not be a symbolic link for built-in verification");
        var exportPath = exports.toFile().getCanonicalFile().toPath();
        var reportPath = reports.toFile().getCanonicalFile().toPath();
        if (passesThroughDirectory(exports, reportPath) || passesThroughDirectory(reports, exportPath))
            throw new GradleException("reportDirectory and exportDirectory must not overlap for built-in verification");
    }

    private static boolean passesThroughDirectory(Path path, Path directory) throws IOException {
        // Cleanup can remove a parent symlink even when the final output resolves outside that directory.
        for (var current = path.toAbsolutePath(); current != null; current = current.getParent()) {
            if (current.toFile().getCanonicalFile().toPath().startsWith(directory)) return true;
        }
        return false;
    }

    /** {@return Gradle's shared worker pool for independent verification cases} */
    @Inject
    protected abstract WorkerExecutor getWorkerExecutor();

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
        String monitoringClasspath =
                tool == Tool.TLC && hasRunnableSpecification && canReuseResults() ? tlcMonitoringClasspath() : "";
        var modules = new TlcModules();
        int failures;
        if (tool == Tool.LEAN && configuredCommand.isEmpty()) {
            failures = verifyLeanModules(sourceDirectory, reportDirectory.toPath(), specifications, launcher);
        } else if (!monitoringClasspath.isEmpty() && specifications.size() > 1) {
            failures = verifyParallelTlc(
                    specifications,
                    reportDirectory.toPath(),
                    exportRoot,
                    launcher,
                    disableTraceFiles,
                    monitoringClasspath,
                    modules);
        } else {
            ProgressLogger progress = tool == Tool.TLC
                    ? getProgressLoggerFactory()
                            .newOperation(VerificationTask.class)
                            .start("Checking TLA+ models", "TLC " + progressBar(0, specifications.size()))
                    : null;
            try {
                failures = verifySpecifications(
                        sourceDirectory,
                        reportDirectory.toPath(),
                        specifications,
                        tool,
                        launcher,
                        disableTraceFiles,
                        exportRoot,
                        progress,
                        monitoringClasspath,
                        modules);
            } finally {
                if (progress != null) progress.completed();
            }
        }
        if (tool == Tool.TLC && failures > 0) {
            getLogger()
                    .lifecycle(
                            "TLC checked {} {} ({} failed)",
                            specifications.size(),
                            specifications.size() == 1 ? "configuration" : "configurations",
                            failures);
        }
        if (failures > 0) {
            throw new GradleException(failures + " specification(s) failed. See " + reportDirectory);
        }
        getLogger().lifecycle("Verification reports are in {}", reportDirectory);
    }

    private int verifySpecifications(
            Path sourceDirectory,
            Path reportDirectory,
            List<File> specifications,
            Tool tool,
            List<String> launcher,
            boolean disableTraceFiles,
            Path exportRoot,
            ProgressLogger progress,
            String monitoringClasspath,
            TlcModules modules)
            throws IOException {
        int failures = 0;
        for (int index = 0; index < specifications.size(); index++) {
            Path specification = specifications.get(index).toPath();
            Path relative = sourceDirectory.relativize(specification);
            Path report = reportDirectory.resolve(relative);
            Path log = report.resolve("verification.log");
            Consumer<String> onLine = null;
            if (progress != null) {
                var bar = "TLC " + progressBar(index, specifications.size());
                var status = bar + " " + relative;
                progress.progress(status);
                getLogger().info("{}", status);
                onLine = new TlcProgress(progress, getLogger(), relative.toString(), () -> bar);
            }
            Files.createDirectories(log.getParent());
            int status;
            try {
                status = runVerifier(
                        tool,
                        launcher,
                        disableTraceFiles,
                        specification,
                        report,
                        log,
                        exportRoot,
                        onLine,
                        monitoringClasspath,
                        modules);
            } catch (GradleException | IllegalArgumentException failure) {
                if (Thread.currentThread().isInterrupted() || VerifierProcess.interrupted(failure)) throw failure;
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
                if (Files.isRegularFile(log)) {
                    var output = Files.readString(log);
                    if (usesAlloyRunner(tool))
                        output = output.lines()
                                .filter(line -> !line.startsWith(AlloyVerifier.MIGRATION_WARNING))
                                .collect(Collectors.joining(System.lineSeparator()));
                    if (!output.isEmpty()) getLogger().error(output);
                }
            }
        }
        return failures;
    }

    private int verifyLeanModules(
            Path sourceDirectory, Path reportDirectory, List<File> specifications, List<String> launcher)
            throws IOException {
        var outputDirectory = getTemporaryDir().toPath().resolve("lean-modules");
        getFileSystemOperations().delete(delete -> delete.delete(outputDirectory));
        Files.createDirectories(outputDirectory);
        var environment = new java.util.HashMap<String, String>();
        String configuredPath = System.getenv("LEAN_PATH");
        String leanPath = outputDirectory.toString();
        if (configuredPath != null && !configuredPath.isBlank()) leanPath += File.pathSeparator + configuredPath;
        environment.put("LEAN_PATH", leanPath);
        int failures = 0;
        List<LeanModules.Module> modules;
        try {
            modules = LeanModules.dependencyOrder(
                    sourceDirectory, specifications.stream().map(File::toPath).toList());
        } catch (IOException invalidImports) {
            throw new GradleException(
                    "Cannot resolve local Lean module dependencies: " + invalidImports.getMessage(), invalidImports);
        }
        for (var module : modules) {
            var relative = sourceDirectory.relativize(module.source());
            var log = reportDirectory.resolve(relative).resolve("verification.log");
            Files.createDirectories(log.getParent());
            var output = outputDirectory.resolve(module.name().replace('.', File.separatorChar) + ".olean");
            Files.createDirectories(output.getParent());
            var command = new ArrayList<>(launcher);
            command.addAll(List.of("-o", output.toString(), module.source().toString()));
            int status = VerifierProcess.execute(
                    getExecOperations(), command, sourceDirectory, log, null, List.of(), environment);
            if (status != 0) {
                failures++;
                getLogger().error("{} failed (exit {}). See {}", relative, status, log);
                if (Files.isRegularFile(log)) getLogger().error(Files.readString(log));
            } else {
                getLogger().info("{} passed. See {}", relative, log);
            }
        }
        return failures;
    }

    private static String progressBar(int completed, int total) {
        int width = 10;
        int filled = (int) ((long) completed * width / total);
        return "[" + "=".repeat(filled) + " ".repeat(width - filled) + "] " + completed + "/" + total;
    }

    private int runVerifier(
            Tool tool,
            List<String> launcher,
            boolean disableTraceFiles,
            Path specification,
            Path report,
            Path log,
            Path exportRoot,
            Consumer<String> onLine,
            String monitoringClasspath,
            TlcModules modules)
            throws IOException {
        if (tool == Tool.TLC && !getCommandLine().get().isEmpty()) {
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
            var evaluateSnapshots = false;
            ModelDirectives exports = null;
            ModelDirectives mutations = null;
            if (getVerifyAlliumSnapshots().get() || getExportStates().get()) {
                var declarations = readAlliumDirectives(specification);
                exports = declarations.get("export");
                mutations = declarations.get("mutation");
                evaluateSnapshots = exports.present();
                if (!exports.present()) {
                    mutations.warnIfLegacy(getLogger()::warn);
                    if (getExportStates().get() || !mutations.lines().isEmpty()) {
                        throw new GradleException(
                                "Allium snapshot verification requires @formal.export directives: " + specification);
                    }
                }
            }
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
                            output,
                            exports,
                            mutations,
                            getLogger()::warn);
                    Files.writeString(
                            log,
                            "\nFinite snapshots checked: " + count + "; named mutations verified.\n",
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Allium verification interrupted", e);
                } catch (IOException | IllegalArgumentException | IllegalStateException e) {
                    Files.writeString(log, "\n" + e.getMessage(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    getLogger().error(e.getMessage());
                    failed = true;
                }
            }
            return failed ? 1 : 0;
        }

        if (getCommandLine().get().isEmpty() && tool == Tool.TLC) {
            return tlcRun(
                            launcher,
                            disableTraceFiles,
                            specification,
                            report,
                            getTemporaryDir().toPath(),
                            exportRoot,
                            monitoringClasspath,
                            modules)
                    .run(getExecOperations(), onLine);
        }

        if (usesAlloyRunner(tool)) {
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
            return VerifierProcess.execute(getExecOperations(), command, specification.getParent(), log, line -> {
                if (line.startsWith(AlloyVerifier.MIGRATION_WARNING))
                    getLogger().warn(line.substring(AlloyVerifier.MIGRATION_WARNING.length()));
            });
        }

        var command = new ArrayList<>(launcher);
        command.addAll(verificationArguments(tool, specification, report, disableTraceFiles));

        return execute(command, specification.getParent(), log);
    }

    private static Map<String, ModelDirectives> readAlliumDirectives(Path specification) {
        try {
            return ModelDirectives.readAll(
                    specification, ModelDirectives.Language.ALLIUM, Set.of("export", "mutation"));
        } catch (IOException failure) {
            throw new GradleException(failure.getMessage(), failure);
        }
    }

    private boolean usesAlloyRunner(Tool tool) {
        return getCommandLine().get().isEmpty()
                && tool == Tool.ALLOY
                && (getRequireExpectations().get() || getExportStates().get());
    }

    private String tlcMonitoringClasspath() {
        var distribution = getToolFile().get().getAsFile();
        try (var jar = new JarFile(distribution)) {
            var manifest = jar.getManifest();
            if (manifest != null
                    && "tlc2.TLC".equals(manifest.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS))) {
                return distribution + File.pathSeparator + getRunnerClasspath().getAsPath();
            }
        } catch (IOException ignored) {
            // Let the normal launcher report invalid or unavailable distributions.
        }
        return "";
    }

    private TlcRun tlcRun(
            List<String> launcher,
            boolean disableTraceFiles,
            Path specification,
            Path report,
            Path scratch,
            Path exports,
            String monitoringClasspath,
            TlcModules modules) {
        var launch = modules.resolve(tlcModuleFor(specification.toFile()).toPath());
        return new TlcRun(
                specification.toFile(),
                launch.module(),
                launch.argument(),
                getSourceDirectory().get().getAsFile(),
                report.toFile(),
                scratch.toFile(),
                exports == null ? null : exports.toFile(),
                launcher,
                getArguments().get(),
                disableTraceFiles,
                getExportStates().get(),
                getExportCounterexamples().get(),
                monitoringClasspath);
    }

    private int verifyParallelTlc(
            List<File> specifications,
            Path reports,
            Path exports,
            List<String> launcher,
            boolean disableTraceFiles,
            String monitoringClasspath,
            TlcModules modules) {
        var source = getSourceDirectory().get().getAsFile().toPath();
        var scratch = getTemporaryDir().toPath().resolve("configurations");
        var queue = getWorkerExecutor().noIsolation();
        var batch = TlcWork.startBatch(getProgressLoggerFactory(), specifications.size());
        try {
            try {
                for (var specification : specifications) {
                    var path = specification.toPath();
                    var relative = source.relativize(path);
                    var run = tlcRun(
                            launcher,
                            disableTraceFiles,
                            path,
                            reports.resolve(relative),
                            scratch.resolve(relative),
                            exports,
                            monitoringClasspath,
                            modules);
                    queue.submit(TlcWork.class, parameters -> {
                        parameters.getRun().set(run);
                        parameters.getBatchId().set(batch);
                    });
                }
            } finally {
                queue.await();
            }
            return 0;
        } catch (WorkerExecutionException failure) {
            int failed = failure.getCauses().size();
            getLogger().lifecycle("TLC checked {} configurations ({} failed)", specifications.size(), failed);
            throw new GradleException(failed + " specification(s) failed. See " + reports, failure);
        } finally {
            TlcWork.endBatch(batch);
        }
    }

    private int execute(List<String> command, Path workingDirectory, Path log) throws IOException {
        return VerifierProcess.execute(getExecOperations(), command, workingDirectory, log);
    }

    static List<String> verificationArguments(Tool tool, Path specification, Path report, boolean disableTraceFiles) {
        return switch (tool) {
            case ALLIUM -> List.of(specification.toString());
            case ALLOY -> List.of("-o", report.resolve("results").toString(), specification.toString());
            case LEAN -> List.of(specification.toString());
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
                var actual = tool == Tool.LEAN
                        ? LeanDistribution.archiveChecksum(distribution)
                        : HexFormat.of()
                                .formatHex(
                                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(distribution)));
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
        if (tool == Tool.LEAN) {
            Path launcher = LeanDistribution.forHost()
                    .provision(
                            distribution,
                            getToolVersion().getOrElse(LeanDistribution.VERSION),
                            getToolDirectory().get().getAsFile().toPath(),
                            getArchiveOperations(),
                            getFileSystemOperations(),
                            getLogger());
            return List.of(
                    launcher.toString(),
                    "-DwarningAsError=true",
                    "--root",
                    getSourceDirectory().get().getAsFile().getAbsolutePath());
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
