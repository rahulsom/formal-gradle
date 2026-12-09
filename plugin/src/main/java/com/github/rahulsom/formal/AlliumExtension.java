package com.github.rahulsom.formal;

import org.gradle.api.provider.Property;

public abstract class AlliumExtension extends VerificationExtension {
    public abstract Property<String> getDownloadBaseUrl();

    public String distribution(String version) {
        return AlliumDistribution.forHost().dependencyNotation(version);
    }
}
