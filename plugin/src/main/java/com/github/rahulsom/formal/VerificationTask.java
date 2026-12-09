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

@DisableCachingByDefault(because = "Verification runs external tools")
public abstract class VerificationTask extends DefaultTask {
    private static final Pattern MAJOR_MINOR_VERSION = Pattern.compile("^(\\d+)\\.(\\d+)");

    public enum Tool {
        ALLIUM, TLC, ALLOY
    }

    @Input
    public abstract Property<Tool> getTool();

    @Input
    public abstract ListProperty<String> getCommandLine();

    @Input
    public abstract Property<Boolean> getOffline();

    @Input
    @Optional
    public abstract Property<String> getDownloadBaseUrl();

    @InputFile
    @Optional
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getToolFile();

    @Input
    @Optional
    public abstract Property<String> getToolVersion();

    @Internal
    public abstract DirectoryProperty getToolDirectory();

    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSpecifications();

    @OutputDirectory
    public abstract DirectoryProperty getReportDirectory();

    @Inject
    protected abstract ExecOperations getExecOperations();

    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    @Inject
    protected abstract ArchiveOperations getArchiveOperations();

    @TaskAction
    public void verify() throws IOException {
        Path sourceDirectory = getSourceDirectory().get().getAsFile().toPath();
        File reportDirectory = getReportDirectory().get().getAsFile();
        getFileSystemOperations().delete(spec -> spec.delete(reportDirectory));
        var specifications = getSpecifications().getFiles().stream().sorted().toList();
        Tool tool = getTool().get();
        var configuredCommand = getCommandLine().get();
        boolean hasRunnableSpecification = specifications.stream().anyMatch(file -> tool != Tool.TLC || tlcModuleFor(file).isFile());
        var launcher = configuredCommand.isEmpty() && hasRunnableSpecification ? provisionCommand(tool) : configuredCommand;
        boolean disableTraceFiles = tool == Tool.TLC
            && (!configuredCommand.isEmpty() || usesTlcTraceOptions(getToolVersion().getOrElse("")));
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

    private int runVerifier(Tool tool, List<String> launcher, boolean disableTraceFiles, Path specification, Path report,
                            Path log) throws IOException {
        if (tool == Tool.TLC) {
            File moduleFile = tlcModuleFor(specification.toFile());
            if (!moduleFile.isFile()) {
                Files.writeString(log, "Missing TLA+ module " + moduleFile.getName() + System.lineSeparator(),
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
            return getExecOperations().exec(spec -> {
                spec.workingDir(specification.getParent());
                spec.commandLine(command);
                spec.getEnvironment().remove(AlliumDistribution.GITHUB_TOKEN_ENV);
                spec.setStandardOutput(sharedLog);
                spec.setErrorOutput(sharedLog);
                spec.setIgnoreExitValue(true);
            }).getExitValue();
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
                arguments.addAll(List.of("-metadir", report.resolve("states").toString(), "-config",
                    specification.getFileName().toString(), tlcModuleFor(specification.toFile()).getName()));
                yield arguments;
            }
        };
    }

    static boolean usesTlcTraceOptions(String version) {
        var parts = MAJOR_MINOR_VERSION.matcher(version);
        return parts.find() && (Integer.parseInt(parts.group(1)) > 1
            || Integer.parseInt(parts.group(1)) == 1 && Integer.parseInt(parts.group(2)) >= 8);
    }

    static File tlcModuleFor(File configuration) {
        String name = configuration.getName();
        return new File(configuration.getParentFile(), name.substring(0, name.lastIndexOf('.')) + ".tla");
    }

    private List<String> provisionCommand(Tool tool) throws IOException {
        Path distribution = getToolFile().get().getAsFile().toPath();
        if (tool == Tool.ALLIUM) {
            Path launcher = AlliumDistribution.forHost().provision(distribution, getToolVersion().get(),
                getToolDirectory().get().getAsFile().toPath(), getDownloadBaseUrl().get(), getOffline().get(),
                getArchiveOperations(), getLogger());
            return List.of(launcher.toString(), "check");
        }
        String java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java")
            .toString();
        String jar = distribution.toString();
        return tool == Tool.ALLOY ? List.of(java, "-jar", jar, "exec") : List.of(java, "-jar", jar);
    }
}
