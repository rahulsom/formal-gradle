package com.github.rahulsom.formal;

import java.util.List;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileTree;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

public abstract class VerifierSources implements ValueSource<Boolean, VerifierSources.Parameters> {
    public interface Parameters extends ValueSourceParameters {
        DirectoryProperty getDirectory();

        Property<String> getFilePattern();

        ListProperty<String> getIncludes();

        ListProperty<String> getExcludes();

        Property<Boolean> getRequiresTlcModule();
    }

    @Override
    public Boolean obtain() {
        var parameters = getParameters();
        var files = matching(parameters.getDirectory().get(), parameters.getFilePattern().get(),
            parameters.getIncludes().get(), parameters.getExcludes().get());
        if (parameters.getRequiresTlcModule().get()) {
            return files.getFiles().stream().anyMatch(file -> VerificationTask.tlcModuleFor(file).isFile());
        }
        return !files.isEmpty();
    }

    static FileTree matching(Directory directory, String filePattern, List<String> includes, List<String> excludes) {
        return directory.getAsFileTree().matching(patterns -> patterns.include(filePattern)).matching(patterns -> {
            patterns.include(includes);
            patterns.exclude(excludes);
        });
    }
}
