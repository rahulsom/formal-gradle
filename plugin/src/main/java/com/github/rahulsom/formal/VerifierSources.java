package com.github.rahulsom.formal;

import java.io.File;
import java.util.List;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileTree;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

/**
 * Tracks whether sources require a resolved verifier distribution as a configuration-cache input.
 * Source changes can therefore update tool resolution when Gradle reuses a cached configuration.
 */
public abstract class VerifierSources implements ValueSource<Boolean, VerifierSources.Parameters> {
    /** Creates a value source whose parameters are supplied by Gradle. */
    public VerifierSources() {}

    /** Defines the source selection shared by verification and conformance discovery. */
    public interface SelectionParameters extends ValueSourceParameters {
        /**
         * Returns the root against which all source patterns are evaluated.
         *
         * @return the source directory supplied by the language extension
         */
        DirectoryProperty getDirectory();

        /**
         * Restricts selection to files recognized by the chosen verifier.
         *
         * @return the language's Ant-style file pattern
         */
        Property<String> getFilePattern();

        /**
         * Further restricts the language's files using source-relative Ant-style patterns.
         *
         * @return the extension's include patterns
         */
        ListProperty<String> getIncludes();

        /**
         * Removes matching files from selection using source-relative Ant-style patterns.
         *
         * @return the extension's exclude patterns
         */
        ListProperty<String> getExcludes();
    }

    /** Adds the runnable-model requirements used to decide whether a tool is needed. */
    public interface Parameters extends SelectionParameters {
        /**
         * Controls whether a selected configuration needs a same-named sibling {@code .tla} module to be runnable.
         *
         * @return whether the selected language is TLC
         */
        Property<Boolean> getRequiresTlcModule();
    }

    /**
     * Evaluates source eligibility without resolving or provisioning a verifier.
     *
     * @return whether at least one matching specification is runnable
     */
    @Override
    public Boolean obtain() {
        var parameters = getParameters();
        var files = matching(
                parameters.getDirectory().get(),
                parameters.getFilePattern().get(),
                parameters.getIncludes().get(),
                parameters.getExcludes().get());
        if (parameters.getRequiresTlcModule().get()) {
            return files.getFiles().stream()
                    .anyMatch(file -> VerificationTask.tlcModuleFor(file).isFile());
        }
        return !files.isEmpty();
    }

    static List<String> relativePaths(Directory sourceDirectory, FileCollection selectedFiles) {
        var source = sourceDirectory.getAsFile().toPath().normalize();
        return selectedFiles.getFiles().stream()
                .map(File::toPath)
                .map(path -> source.relativize(path.normalize()).toString())
                .sorted()
                .toList();
    }

    static FileTree matching(Directory directory, String filePattern, List<String> includes, List<String> excludes) {
        return directory
                .getAsFileTree()
                .matching(patterns -> patterns.include(filePattern))
                .matching(patterns -> {
                    patterns.include(includes);
                    patterns.exclude(excludes);
                });
    }
}
