package com.github.rahulsom.formal;

import groovy.json.JsonException;
import groovy.json.JsonSlurper;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.logging.Logger;

record OpenJmlDistribution(String classifier) {
    static final String VERSION = "21.0.29";
    static final String DOWNLOAD_BASE_URL = "https://github.com/OpenJML/OpenJML/releases/download";
    static final String GITHUB_TOKEN_ENV = "FORMAL_OPENJML_GITHUB_TOKEN";
    private static final String RECEIPT = ".verified-sha256";

    static OpenJmlDistribution forHost() {
        return forPlatform(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static OpenJmlDistribution forPlatform(String os, String arch) {
        var system = os.toLowerCase(Locale.ROOT);
        var architecture = switch (arch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x86_64";
            case "arm64", "aarch64" -> "arm64";
            default -> "";
        };
        if (system.startsWith("mac") && !architecture.isEmpty())
            return new OpenJmlDistribution("macos-" + architecture);
        if (system.startsWith("linux") && !architecture.isEmpty())
            return new OpenJmlDistribution(architecture.equals("arm64") ? "ubuntu-arm64" : "ubuntu-24.04");
        if (system.startsWith("windows") && architecture.equals("x86_64")) return new OpenJmlDistribution("windows");
        throw new GradleException("No managed OpenJML distribution for " + os + " " + arch);
    }

    String fileName(String version) {
        if (!version.matches("[0-9][0-9A-Za-z._+-]*"))
            throw new GradleException("Expected an OpenJML release version without a leading v, got: " + version);
        return "openjml-" + classifier + "-" + version + ".zip";
    }

    URI downloadUri(String baseUrl, String version) {
        return TlaToolDistribution.repositoryUri(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/")
                .resolve(version + "/" + fileName(version));
    }

    String script(String name) {
        return name + (classifier.equals("windows") ? ".bat" : "");
    }

    Path cacheDirectory(Path cache, String version, URI source) {
        try {
            var identity = HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(source.toString().getBytes(StandardCharsets.UTF_8)));
            return cache.resolve(version).resolve(classifier).resolve(identity);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    void provision(
            String version,
            String baseUrl,
            String pin,
            boolean offline,
            Path cache,
            Path installation,
            ArchiveOperations archives,
            FileSystemOperations files,
            Logger logger)
            throws IOException {
        var source = downloadUri(baseUrl, version);
        var directory = cacheDirectory(cache, version, source);
        Files.createDirectories(directory);
        try (var channel = FileChannel.open(
                        directory.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = lock(channel)) {
            var archive = directory.resolve(fileName(version));
            var receipt = directory.resolve(RECEIPT);
            var expected = pin == null ? cachedChecksum(receipt, source) : validateChecksum(pin);
            if (expected == null) {
                if (offline && !source.getScheme().equals("file"))
                    throw new GradleException(
                            "No verified OpenJML archive is available offline. Run once online, use a file mirror, or set openjml.toolSha256.");
                expected = source.equals(downloadUri(DOWNLOAD_BASE_URL, version))
                        ? githubChecksum(version)
                        : TlaToolDistribution.mirrorChecksum(source);
            }
            if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)
                    || !checksum(archive).equals(expected)) {
                if (offline && !source.getScheme().equals("file"))
                    throw new GradleException(
                            "No verified OpenJML archive is available offline (missing archive or SHA-256 mismatch).");
                logger.lifecycle("Downloading OpenJML {} from {}", version, source);
                download(source, archive, expected);
            }
            writeAtomically(receipt, source + "\n" + expected + "\n");
            var identity = source + "\n" + expected + "\n";
            if (verified(installation, identity)) return;
            logger.lifecycle("Installing OpenJML {} in {}", version, installation);
            Files.createDirectories(installation.getParent());
            var staged = Files.createTempDirectory(installation.getParent(), "openjml-install-");
            try {
                files.copy(copy -> copy.from(archives.zipTree(archive.toFile())).into(staged));
                for (var required : List.of(
                        script("openjml"),
                        script("openjml-java"),
                        "jmlruntime.jar",
                        "jdk/bin/java" + (classifier.equals("windows") ? ".exe" : ""),
                        "specs/java/lang/Object.jml")) {
                    if (!Files.isRegularFile(staged.resolve(required), LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("Incomplete OpenJML distribution: missing " + required);
                }
                if (!classifier.equals("windows")) executableFiles(staged);
                Files.writeString(staged.resolve(RECEIPT), identity + manifest(staged));
                files.delete(spec -> spec.delete(installation));
                Files.move(staged, installation, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                files.delete(spec -> spec.delete(staged));
            }
        }
    }

    private static FileLock lock(FileChannel channel) throws IOException {
        while (true) {
            try {
                return channel.lock();
            } catch (OverlappingFileLockException overlapping) {
                // Other plugin class loaders share JVM file locks but cannot share a class monitor.
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    var failure = new InterruptedIOException("Interrupted while waiting for the OpenJML cache lock");
                    failure.initCause(interrupted);
                    throw failure;
                }
            }
        }
    }

    private static String cachedChecksum(Path receipt, URI source) {
        try {
            if (!Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS) || Files.size(receipt) > 4096) return null;
            var lines = Files.readAllLines(receipt);
            return lines.size() == 2 && lines.get(0).equals(source.toString()) ? validateChecksum(lines.get(1)) : null;
        } catch (IOException damagedReceipt) {
            return null;
        }
    }

    private static void download(URI source, Path archive, String expected) throws IOException {
        var staged = Files.createTempFile(archive.getParent(), "download-", ".part");
        try {
            try (var input = openConnection(source).getInputStream()) {
                Files.copy(input, staged, StandardCopyOption.REPLACE_EXISTING);
            }
            if (!checksum(staged).equals(expected))
                throw new GradleException("SHA-256 mismatch for OpenJML archive from " + source);
            Files.move(staged, archive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void writeAtomically(Path target, String contents) throws IOException {
        var staged = Files.createTempFile(target.getParent(), "receipt-", ".tmp");
        try {
            Files.writeString(staged, contents);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void executableFiles(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (var file : paths.filter(Files::isRegularFile).toList()) {
                var relative = directory.relativize(file).toString().replace('\\', '/');
                if (relative.startsWith("jdk/bin/")
                        || relative.equals("jdk/lib/jspawnhelper")
                        || relative.startsWith("Solvers-") && !relative.endsWith(".jar")
                        || List.of(
                                        "openjml",
                                        "openjml-java",
                                        "openjml-compile",
                                        "openjml-run",
                                        "openjml-lsp",
                                        "mac-setup",
                                        "os-name.sh",
                                        "setup-vars",
                                        "setup-exports",
                                        "install-vscode-extension")
                                .contains(relative)) {
                    if (!file.toFile().setExecutable(true) && !Files.isExecutable(file))
                        throw new IOException("Cannot make OpenJML executable: " + file);
                }
            }
        }
    }

    private static boolean verified(Path installation, String identity) {
        try {
            var receipt = installation.resolve(RECEIPT);
            return Files.isDirectory(installation, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(receipt).equals(identity + manifest(installation));
        } catch (IOException damagedInstallation) {
            return false;
        }
    }

    private static String manifest(Path directory) throws IOException {
        var manifest = new StringBuilder();
        try (var paths = Files.walk(directory)) {
            for (var file : paths.sorted().toList()) {
                if (Files.isSymbolicLink(file))
                    throw new IOException("Unexpected symlink in OpenJML installation: " + file);
                if (Files.isRegularFile(file) && !file.equals(directory.resolve(RECEIPT))) {
                    manifest.append(checksum(file))
                            .append(' ')
                            .append(Files.isExecutable(file) ? 'x' : '-')
                            .append(' ')
                            .append(directory.relativize(file))
                            .append('\n');
                }
            }
        }
        return manifest.toString();
    }

    private String githubChecksum(String version) throws IOException {
        var uri = URI.create("https://api.github.com/repos/OpenJML/OpenJML/releases/tags/" + version);
        var connection = (HttpURLConnection) openConnection(uri);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        var token = System.getenv(GITHUB_TOKEN_ENV);
        if (token != null && !token.isBlank()) connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
                throw new IOException("Could not read OpenJML release metadata (HTTP " + connection.getResponseCode()
                        + ") from " + uri);
            try (var reader = new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)) {
                return checksumFromGitHubRelease(reader, version);
            }
        } finally {
            connection.disconnect();
        }
    }

    String checksumFromGitHubRelease(Reader reader, String version) throws IOException {
        Object metadata;
        try {
            metadata = new JsonSlurper().parse(reader);
        } catch (JsonException failure) {
            throw new IOException("Could not read OpenJML release metadata", failure);
        }
        if (metadata instanceof Map<?, ?> release && release.get("assets") instanceof List<?> assets) {
            for (var item : assets) {
                if (item instanceof Map<?, ?> asset
                        && fileName(version).equals(asset.get("name"))
                        && asset.get("digest") instanceof String digest
                        && digest.startsWith("sha256:")) return validateChecksum(digest.substring(7));
            }
        }
        throw new IOException(
                "No SHA-256 digest for " + fileName(version) + ". Set openjml.toolSha256 to provide it explicitly.");
    }

    private static String validateChecksum(String value) throws IOException {
        if (!value.matches("[0-9a-fA-F]{64}")) throw new IOException("Invalid OpenJML SHA-256 checksum");
        return value.toLowerCase(Locale.ROOT);
    }

    private static URLConnection openConnection(URI uri) throws IOException {
        var connection = uri.toURL().openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        return connection;
    }

    private static String checksum(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                var buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
