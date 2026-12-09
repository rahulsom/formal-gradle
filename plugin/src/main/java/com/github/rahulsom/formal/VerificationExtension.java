package com.github.rahulsom.formal;

import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;

public abstract class VerificationExtension {
    public abstract DirectoryProperty getSourceDirectory();

    public abstract ListProperty<String> getIncludes();

    public abstract ListProperty<String> getExcludes();

    public abstract ListProperty<String> getCommandLine();
}
