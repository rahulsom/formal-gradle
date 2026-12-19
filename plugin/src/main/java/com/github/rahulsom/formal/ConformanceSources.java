package com.github.rahulsom.formal;

import java.io.File;
import javax.inject.Inject;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;

abstract class ConformanceSources implements ValueSource<Boolean, ConformanceSources.Parameters> {
    @Inject
    public ConformanceSources() {}

    interface Parameters extends VerifierSources.Parameters {
        Property<Boolean> getInferBindings();
    }

    @Override
    public Boolean obtain() {
        var parameters = getParameters();
        var files = VerifierSources.matching(
                        parameters.getDirectory().get(),
                        parameters.getFilePattern().get(),
                        parameters.getIncludes().get(),
                        parameters.getExcludes().get())
                .getFiles();
        // Automatic exports must not turn an ordinary CLI check into a missing-plan failure.
        if (parameters.getFilePattern().get().equals("**/*.allium")
                && files.stream().anyMatch(file -> !sibling(file, ".export").isFile())) {
            return false;
        }
        return files.stream().anyMatch(file -> {
            var eligible = parameters.getRequiresTlcModule().get()
                    ? sibling(file, ".tla").isFile()
                    : sibling(file, ".export").isFile();
            return eligible
                    && (parameters.getInferBindings().get()
                            || sibling(file, ".bindings").isFile());
        });
    }

    private static File sibling(File file, String extension) {
        var name = file.getName();
        return new File(file.getParentFile(), name.substring(0, name.lastIndexOf('.')) + extension);
    }
}
