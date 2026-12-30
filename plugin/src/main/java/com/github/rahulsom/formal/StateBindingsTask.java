package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.ModelDirectives;
import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.util.Map;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;

@CacheableTask
abstract class StateBindingsTask extends DefaultTask {
    @Inject
    public StateBindingsTask() {
        getExternalBindingInputs().convention(Map.of());
    }

    @Input
    public abstract Property<StateBindings.Format> getFormat();

    @Internal
    public abstract DirectoryProperty getSourceDirectory();

    @Input
    public abstract ListProperty<String> getSchemaPaths();

    @Input
    public abstract ListProperty<String> getValidationPaths();

    @Input
    public abstract ListProperty<String> getPrimarySchemaPaths();

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getBindingFiles();

    // Individual keys preserve external paths when the aggregate fingerprints share a basename.
    @Nested
    public abstract MapProperty<String, ExternalBindingInput> getExternalBindingInputs();

    public static final class ExternalBindingInput implements Serializable {
        private final File file;

        ExternalBindingInput(File file) {
            this.file = file;
        }

        @InputFiles
        @IgnoreEmptyDirectories
        @PathSensitive(PathSensitivity.NONE)
        public File getFile() {
            return file;
        }
    }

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
        var source = getSourceDirectory().get().getAsFile().toPath().normalize();
        var format = getFormat().get();
        for (var path : getValidationPaths().get()) {
            var model = source.resolve(path).normalize();
            ModelDirectives.read(model, "binding");
            if (format == StateBindings.Format.ALLIUM || format == StateBindings.Format.ALLOY)
                ModelDirectives.read(model, "export");
        }
        StateBindings.generate(
                format,
                source,
                getOutputDirectory().get().getAsFile().toPath(),
                getSchemaPaths().get().stream()
                        .map(path -> source.resolve(path).normalize())
                        .toList(),
                getBindingPackage().getOrNull(),
                getReportDirectory().getAsFile().map(File::toPath).getOrNull(),
                getLogger()::warn,
                getPrimarySchemaPaths().get().stream()
                        .map(path -> source.resolve(path).normalize())
                        .toList());
    }
}
