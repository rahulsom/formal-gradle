package com.github.rahulsom.formal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpenJmlModulePathTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"descriptor", "automatic", "multiRelease", "futureRelease", "classes"})
    void separatesModulesFromPlainClasspathEntries(String kind) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        var modular = directory.resolve(kind + ".jar");
        if (kind.equals("classes")) {
            Files.createDirectories(modular);
            Files.writeString(modular.resolve("module-info.class"), "descriptor");
        } else {
            if (kind.equals("automatic")) manifest.getMainAttributes().putValue("Automatic-Module-Name", "library");
            if (kind.equals("multiRelease") || kind.equals("futureRelease"))
                manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
            try (var jar = new JarOutputStream(Files.newOutputStream(modular), manifest)) {
                if (!kind.equals("automatic")) {
                    jar.putNextEntry(new JarEntry(
                            kind.equals("futureRelease")
                                    ? "META-INF/versions/25/module-info.class"
                                    : kind.equals("multiRelease")
                                            ? "META-INF/versions/9/module-info.class"
                                            : "module-info.class"));
                    jar.write(0);
                    jar.closeEntry();
                }
            }
        }
        var plain = directory.resolve("plain.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(plain), new Manifest())) {}
        var entries = List.of(plain.toFile(), modular.toFile());
        var inferred = OpenJmlModulePath.infer(true, entries, 21);
        if (kind.equals("futureRelease")) {
            assertThat(inferred.modulePath()).isEmpty();
            assertThat(inferred.classpath()).containsExactlyElementsOf(entries);
            assertThat(OpenJmlModulePath.infer(true, entries, 25).modulePath()).containsExactly(modular.toFile());
        } else {
            assertThat(inferred.modulePath()).containsExactly(modular.toFile());
            assertThat(inferred.classpath()).containsExactly(plain.toFile());
        }
        var disabled = OpenJmlModulePath.infer(false, entries, 21);
        assertThat(disabled.classpath()).containsExactlyElementsOf(entries);
        assertThat(disabled.modulePath()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"21,21", "25.0.1,25", "21-internal,21"})
    void readsTheManagedJdkVersion(String version, int feature) throws Exception {
        var jdk = Files.createDirectories(directory.resolve("jdk"));
        Files.writeString(jdk.resolve("release"), "JAVA_VERSION=\"" + version + "\"\n");
        assertThat(OpenJmlModulePath.javaFeature(directory)).isEqualTo(feature);
    }
}
