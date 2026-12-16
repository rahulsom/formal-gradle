package com.github.rahulsom.formal;

import io.github.rahulsom.formal.support.StateExports;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.process.CommandLineArgumentProvider;

abstract class ExportedStatesArguments implements CommandLineArgumentProvider {
    @Inject
    public ExportedStatesArguments() {}

    @Input
    public abstract Property<String> getLanguage();

    @Input
    public abstract Property<Boolean> getEnabled();

    @Internal
    public abstract DirectoryProperty getDirectory();

    @Override
    public Iterable<String> asArguments() {
        return getEnabled().get()
                ? List.of("-D" + StateExports.directoryProperty(getLanguage().get()) + "="
                        + getDirectory().get().getAsFile().getAbsolutePath())
                : List.of();
    }
}
