package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/** Downloads, verifies, and installs the OpenJML JDK and bundled solvers. */
@DisableCachingByDefault(because = "Managed installations have their own verified archive cache and permission checks")
public abstract class OpenJmlProvisionTask extends DefaultTask {
    /** Creates a provisioner that verifies the cached installation on each invocation. */
    public OpenJmlProvisionTask() {
        getOsName().convention(System.getProperty("os.name"));
        getOsArch().convention(System.getProperty("os.arch"));
        getProtectedRuntimePaths().convention(List.of());
        getOutputs().upToDateWhen(task -> false);
    }

    /** {@return Java sources that require the tool, including their producer dependencies} */
    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSources();

    /** {@return specification roots protected from installation cleanup} */
    @InputFiles
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSpecificationPath();

    /** {@return compiler dependencies protected from installation cleanup} */
    @Classpath
    public abstract ConfigurableFileCollection getClasspath();

    /** {@return runtime input paths protected without depending on RAC compilation or application execution} */
    @Input
    public abstract ListProperty<String> getProtectedRuntimePaths();

    /** {@return the OpenJML release version} */
    @Input
    public abstract Property<String> getVersion();

    /** {@return the HTTPS or file release repository} */
    @Input
    public abstract Property<String> getDownloadBaseUrl();

    /** {@return the optional explicit archive checksum} */
    @Input
    @Optional
    public abstract Property<String> getToolSha256();

    /** {@return whether network access is disabled} */
    @Input
    public abstract Property<Boolean> getOffline();

    /** {@return the operating system used to select a distribution} */
    @Input
    public abstract Property<String> getOsName();

    /** {@return the architecture used to select a distribution} */
    @Input
    public abstract Property<String> getOsArch();

    /** {@return the shared, lock-protected archive cache under Gradle User Home} */
    @Internal
    public abstract DirectoryProperty getArchiveDirectory();

    /** {@return the managed installation consumed by the compiler and runtime} */
    @OutputDirectory
    public abstract DirectoryProperty getInstallationDirectory();

    /** {@return Gradle's archive service} */
    @Inject
    protected abstract ArchiveOperations getArchiveOperations();

    /** {@return Gradle's file operations service} */
    @Inject
    protected abstract FileSystemOperations getFileSystemOperations();

    /**
     * Reuses a verified installation or repairs it from a verified archive.
     * @throws IOException if downloading, verification, or installation fails
     */
    @TaskAction
    public void provision() throws IOException {
        var installation = getInstallationDirectory().get().getAsFile().toPath();
        var archive = getArchiveDirectory().get().getAsFile().toPath();
        var protectedInputs = new ArrayList<>(getSources().getFiles());
        protectedInputs.addAll(getSpecificationPath().getFiles());
        protectedInputs.addAll(getClasspath().getFiles());
        getProtectedRuntimePaths().get().stream().map(File::new).forEach(protectedInputs::add);
        OpenJmlExecution.separate(installation, protectedInputs);
        OpenJmlExecution.separate(archive, protectedInputs);
        OpenJmlExecution.separate(installation, List.of(archive.toFile()));
        OpenJmlDistribution.forPlatform(getOsName().get(), getOsArch().get())
                .provision(
                        getVersion().get(),
                        getDownloadBaseUrl().get(),
                        getToolSha256().getOrNull(),
                        getOffline().get(),
                        archive,
                        installation,
                        getArchiveOperations(),
                        getFileSystemOperations(),
                        getLogger());
    }
}
