package io.github.rahulsom.formal.support;

import java.nio.file.Path;

/** Locates state exports configured for a test JVM. */
public final class StateExports {
    private StateExports() {}

    /**
     * Returns the JVM property used to configure a verifier's export directory.
     * @param language the verifier language
     * @return the property name
     */
    public static String directoryProperty(String language) {
        return "formal." + language + ".exportDirectory";
    }

    /**
     * Returns the configured export directory.
     * @param language the verifier language
     * @return the configured directory
     */
    public static Path directory(String language) {
        String property = directoryProperty(language);
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing " + property + "; run the tests through Gradle with state exports enabled");
        }
        return Path.of(value);
    }
}
