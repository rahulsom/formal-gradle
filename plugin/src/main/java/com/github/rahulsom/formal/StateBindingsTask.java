package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

@CacheableTask
abstract class StateBindingsTask extends DefaultTask {
    @Inject
    public StateBindingsTask() {}

    @Input
    public abstract Property<StateBindings.Format> getFormat();

    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getBindingFiles();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSpecifications();

    @Input
    @Optional
    public abstract Property<String> getBindingPackage();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @TaskAction
    public void generate() throws IOException {
        StateBindings.generate(
                getFormat().get(),
                getSourceDirectory().get().getAsFile().toPath(),
                getOutputDirectory().get().getAsFile().toPath(),
                getBindingFiles().getFiles().stream()
                        .filter(file -> file.getName().endsWith(".bindings"))
                        .map(File::toPath)
                        .toList(),
                getSpecifications().getFiles().stream().map(File::toPath).toList(),
                getBindingPackage().getOrNull());
    }
}
