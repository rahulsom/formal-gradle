package com.github.rahulsom.formal;

import java.io.IOException;
import java.util.Properties;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ExternalModuleDependency;

/**
 * Adds the support library to Java test classpaths, preferring this plugin's version.
 * Verifier plugins apply this automatically; apply it separately when tests live in another project.
 */
public class ConformanceTestPlugin implements Plugin<Project> {
    /** Creates the conformance-test support plugin. */
    public ConformanceTestPlugin() {}

    @Override
    public void apply(Project project) {
        addTestSupport(project);
    }

    private static void addTestSupport(Project project) {
        if (project.getConfigurations().findByName("formalVerificationSupport") != null) {
            return;
        }
        var support = project.getConfigurations().create("formalVerificationSupport");
        support.setDescription("Support library for formal-verification conformance tests");
        support.setCanBeResolved(false);
        support.setCanBeConsumed(false);
        var dependency = (ExternalModuleDependency)
                project.getDependencies().create("io.github.rahulsom:formal-verification-support");
        dependency.version(version -> version.prefer(pluginVersion()));
        support.getDependencies().add(dependency);
        project.getPluginManager()
                .withPlugin(
                        "java",
                        ignored -> project.getConfigurations()
                                .named("testImplementation", tests -> tests.extendsFrom(support)));
    }

    private static String pluginVersion() {
        try (var stream =
                ConformanceTestPlugin.class.getResourceAsStream("/META-INF/formal-gradle/plugin.properties")) {
            if (stream == null) {
                throw new GradleException("Missing Formal Gradle plugin version metadata");
            }
            var properties = new Properties();
            properties.load(stream);
            var version = properties.getProperty("version");
            if (version == null || version.isBlank()) {
                throw new GradleException("Missing version in Formal Gradle plugin metadata");
            }
            return version;
        } catch (IOException e) {
            throw new GradleException("Cannot read Formal Gradle plugin version metadata", e);
        }
    }
}
