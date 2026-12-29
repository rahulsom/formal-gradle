package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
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

@CacheableTask
abstract class StateBindingsTask extends DefaultTask {
    @Inject
    public StateBindingsTask() {}

    @Input
    public abstract Property<StateBindings.Format> getFormat();

    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    @Input
    public abstract ListProperty<String> getSchemaPaths();

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getBindingFiles();

    @InputFiles
    @Optional
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getReportDirectory();

    @Input
    @Optional
    public abstract Property<String> getBindingPackage();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @TaskAction
    public void generate() throws IOException {
        var source = getSourceDirectory().get().getAsFile().toPath();
        StateBindings.generate(
                getFormat().get(),
                source,
                getOutputDirectory().get().getAsFile().toPath(),
                getSchemaPaths().get().stream().map(source::resolve).toList(),
                getBindingPackage().getOrNull(),
                getReportDirectory().getAsFile().map(File::toPath).getOrNull());
    }
}
