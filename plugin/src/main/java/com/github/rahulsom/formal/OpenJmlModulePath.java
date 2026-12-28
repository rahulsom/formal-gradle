package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarFile;

record OpenJmlModulePath(List<File> classpath, List<File> modulePath) {
    static OpenJmlModulePath infer(boolean modular, Collection<File> entries, int javaFeature) throws IOException {
        var classpath = new ArrayList<File>();
        var modulePath = new ArrayList<File>();
        for (var entry : entries) {
            (modular && isModule(entry, javaFeature) ? modulePath : classpath).add(entry);
        }
        return new OpenJmlModulePath(classpath, modulePath);
    }

    static int javaFeature(Path installation) throws IOException {
        var release = new Properties();
        try (var input = Files.newInputStream(installation.resolve("jdk/release"))) {
            release.load(input);
        }
        var version = release.getProperty("JAVA_VERSION");
        if (version == null) throw new IOException("The managed OpenJML JDK release file has no JAVA_VERSION");
        return Runtime.Version.parse(version.replace("\"", "")).feature();
    }

    private static boolean isModule(File entry, int javaFeature) throws IOException {
        if (entry.isDirectory()) return Files.isRegularFile(entry.toPath().resolve("module-info.class"));
        if (!entry.isFile() || !entry.getName().endsWith(".jar")) return false;
        try (var jar =
                new JarFile(entry, true, JarFile.OPEN_READ, Runtime.Version.parse(Integer.toString(javaFeature)))) {
            var manifest = jar.getManifest();
            return jar.getJarEntry("module-info.class") != null
                    || manifest != null && manifest.getMainAttributes().getValue("Automatic-Module-Name") != null;
        }
    }
}
