package com.github.rahulsom.formal;

import groovy.json.JsonException;
import groovy.json.JsonSlurper;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.logging.Logger;

record AlliumDistribution(String classifier, String extension, String executable) {
    static final String VERSION = "3.10.0";
    static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/juxt/allium-tools/releases/download";
    static final String GITHUB_TOKEN_ENV = "FORMAL_ALLIUM_GITHUB_TOKEN";

    static AlliumDistribution forHost() {
        return forPlatform(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static AlliumDistribution forPlatform(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String architecture = switch (osArch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x86_64";
            case "arm64", "aarch64" -> "aarch64";
            default -> "";
        };
        if (os.startsWith("mac") && architecture.equals("aarch64")) {
            return allium("aarch64-apple-darwin");
        }
        if (os.startsWith("mac") && architecture.equals("x86_64")) {
            return allium("x86_64-apple-darwin");
        }
        if (os.startsWith("linux") && architecture.equals("aarch64")) {
            return allium("aarch64-unknown-linux-gnu");
        }
        if (os.startsWith("linux") && architecture.equals("x86_64")) {
            return allium("x86_64-unknown-linux-gnu");
        }
        if (os.startsWith("windows") && architecture.equals("x86_64")) {
            return allium("x86_64-pc-windows-msvc");
        }
        throw new GradleException("No bundled Allium distribution for " + osName + " " + osArch
                + ". Configure allium.commandLine to use a local launcher.");
    }

    private static AlliumDistribution allium(String classifier) {
        boolean windows = classifier.endsWith("windows-msvc");
        return new AlliumDistribution(classifier, windows ? "zip" : "tar.gz", windows ? "allium.exe" : "allium");
    }

    String fileName() {
        return "allium-" + classifier + "." + extension;
    }

    String dependencyNotation(String version) {
        return "org.juxt:allium:" + version + ":" + classifier + "@" + extension;
    }

    URI downloadUri(String baseUrl, String version) {
        if (!version.matches("[0-9A-Za-z][0-9A-Za-z._+-]*")) {
            throw new GradleException("Expected a versioned Allium release on alliumTool. "
                    + "Use allium.commandLine for a local executable.");
        }
        URI base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        if (!base.isAbsolute()
                || !List.of("https", "http", "file").contains(base.getScheme().toLowerCase(Locale.ROOT))
                || base.isOpaque()
                || base.getUserInfo() != null
                || base.getQuery() != null
                || base.getFragment() != null) {
            throw new GradleException("allium.downloadBaseUrl must be an absolute HTTPS, HTTP, or file repository URL "
                    + "without credentials, a query, or a fragment.");
        }
        return base.resolve("v" + version + "/" + fileName());
    }

    Path provision(
            Path archive,
            String version,
            Path toolDirectory,
            String baseUrl,
            boolean offline,
            ArchiveOperations archives,
            Logger logger)
            throws IOException {
        URI url = downloadUri(baseUrl, version);
        String actual = archiveChecksum(archive);
        Path launcher = toolDirectory
                .resolve(version)
                .resolve(fileName() + ".unpacked")
                .resolve(actual)
                .resolve(executable);
        var receipt = launcher.resolveSibling(executable + ".sha256");
        if (Files.isRegularFile(launcher)
                && Files.isRegularFile(receipt)
                && archiveChecksum(launcher)
                        .equals(new String(Files.readAllBytes(receipt), StandardCharsets.UTF_8).strip())
                && (File.separatorChar == '\\'
                        || Files.isExecutable(launcher)
                        || launcher.toFile().setExecutable(true, true))) {
            return launcher;
        }
        if (offline && !"file".equalsIgnoreCase(url.getScheme())) {
            throw new GradleException(
                    "The checksum for " + fileName() + " " + version
                            + " is not available for an offline build. Run once online, use a file mirror, or configure commandLine.");
        }

        logger.lifecycle("Verifying Allium {} checksum from {}", version, url);
        String expected = url.equals(downloadUri(DEFAULT_DOWNLOAD_BASE_URL, version))
                ? githubChecksum(version)
                : mirrorChecksum(url);
        if (!actual.equals(expected)) {
            throw new IOException("SHA-256 mismatch for " + url + ": expected " + expected + ", got " + actual);
        }
        Files.createDirectories(launcher.getParent());
        extractLauncher(archive, launcher, archives);
        return launcher;
    }

    private static String archiveChecksum(Path archive) throws IOException {
        var digest = sha256Digest();
        try (var input = new DigestInputStream(Files.newInputStream(archive), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static URI githubRelease(String version) {
        return URI.create("https://api.github.com/repos/juxt/allium-tools/releases/tags/v" + version);
    }

    private String githubChecksum(String version) throws IOException {
        URI release = githubRelease(version);
        var connection = (HttpURLConnection) openConnection(release);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        String token = System.getenv(GITHUB_TOKEN_ENV);
        if (token != null && !token.isBlank()) {
            connection.setRequestProperty("Authorization", "Bearer " + token);
        }
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException(
                        "Could not read Allium release metadata from " + release + " (HTTP " + status + ")");
            }
            try (var reader = new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)) {
                return checksumFromGitHubRelease(reader, release);
            }
        } finally {
            connection.disconnect();
        }
    }

    String checksumFromGitHubRelease(Reader reader, URI releaseUri) throws IOException {
        Object metadata;
        try {
            metadata = new JsonSlurper().parse(reader);
        } catch (JsonException exception) {
            throw new IOException("Could not read Allium release metadata from " + releaseUri, exception);
        }

        if (metadata instanceof Map<?, ?> release && release.get("assets") instanceof List<?> assets) {
            for (Object item : assets) {
                if (item instanceof Map<?, ?> asset
                        && fileName().equals(asset.get("name"))
                        && asset.get("digest") instanceof String digest
                        && digest.startsWith("sha256:")) {
                    return validateChecksum(digest.substring("sha256:".length()), releaseUri.toString());
                }
            }
        }
        throw new IOException("No SHA-256 digest for " + fileName() + " in " + releaseUri);
    }

    private static String mirrorChecksum(URI archive) throws IOException {
        if (openConnection(archive) instanceof HttpURLConnection connection) {
            try {
                connection.setRequestMethod("HEAD");
                String header = connection.getHeaderField("X-Checksum-Sha256");
                if (connection.getResponseCode() / 100 == 2 && header != null) {
                    return validateChecksum(header.strip(), "X-Checksum-Sha256 from " + archive);
                }
            } finally {
                connection.disconnect();
            }
        }

        URI sidecar = URI.create(archive + ".sha256");
        String contents;
        try (var input = openConnection(sidecar).getInputStream()) {
            contents = new String(input.readNBytes(4096), StandardCharsets.US_ASCII).strip();
        } catch (IOException exception) {
            throw new IOException("Could not read the mirror's SHA-256 checksum from " + sidecar, exception);
        }
        return validateChecksum(contents.split("\\s+", 2)[0], sidecar.toString());
    }

    private static String validateChecksum(String checksum, String source) throws IOException {
        if (!checksum.matches("[0-9a-fA-F]{64}")) {
            throw new IOException("Invalid SHA-256 checksum from " + source);
        }
        return checksum.toLowerCase(Locale.ROOT);
    }

    private static URLConnection openConnection(URI uri) throws IOException {
        var connection = uri.toURL().openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        return connection;
    }

    private void extractLauncher(Path download, Path launcher, ArchiveOperations archives) throws IOException {
        var files = extension.equals("zip") ? archives.zipTree(download.toFile()) : archives.tarTree(download.toFile());
        stageAndPublish(
                launcher,
                staged -> {
                    var matches = files.matching(pattern -> pattern.include("**/" + executable))
                            .getFiles();
                    if (matches.size() != 1) {
                        throw new IOException("Expected one " + executable + " in " + fileName());
                    }
                    Files.copy(matches.iterator().next().toPath(), staged, StandardCopyOption.REPLACE_EXISTING);
                    // Publish integrity evidence first so a visible launcher always has a receipt.
                    var receipt = launcher.resolveSibling(executable + ".sha256");
                    var temporaryReceipt = Files.createTempFile(launcher.getParent(), "receipt-", ".tmp");
                    try {
                        Files.writeString(temporaryReceipt, archiveChecksum(staged));
                        publishVerifiedFile(
                                temporaryReceipt,
                                receipt,
                                (source, target) -> Files.move(
                                        source,
                                        target,
                                        StandardCopyOption.ATOMIC_MOVE,
                                        StandardCopyOption.REPLACE_EXISTING));
                    } finally {
                        Files.deleteIfExists(temporaryReceipt);
                    }
                },
                (staged, target) -> Files.move(
                        staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
    }

    @FunctionalInterface
    interface LauncherWriter {
        void write(Path staged) throws IOException;
    }

    @FunctionalInterface
    interface LauncherMover {
        void move(Path staged, Path target) throws IOException;
    }

    static void stageAndPublish(Path launcher, LauncherWriter writer, LauncherMover mover) throws IOException {
        Path staged = Files.createTempFile(launcher.getParent(), "launcher-", ".tmp");
        try {
            writer.write(staged);
            if (File.separatorChar != '\\' && !staged.toFile().setExecutable(true, true)) {
                throw new IOException("Could not make " + launcher.getFileName() + " executable");
            }
            publishVerifiedFile(staged, launcher, mover);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void publishVerifiedFile(Path staged, Path target, LauncherMover mover) throws IOException {
        try {
            mover.move(staged, target);
        } catch (AccessDeniedException | FileAlreadyExistsException failure) {
            // Windows can reject a racing replacement after another caller publishes identical verified bytes.
            if (!Files.isRegularFile(target) || !archiveChecksum(staged).equals(archiveChecksum(target))) throw failure;
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
