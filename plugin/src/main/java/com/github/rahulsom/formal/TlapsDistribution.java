package com.github.rahulsom.formal;

import groovy.json.JsonException;
import groovy.json.JsonSlurper;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.logging.Logger;

record TlapsDistribution(String classifier) {
    static final String VERSION = "1.6.0-pre";
    static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/tlaplus/tlapm/releases/download";
    static final String GITHUB_TOKEN_ENV = "FORMAL_TLAPS_GITHUB_TOKEN";
    private static final String RECEIPT = ".verified-sha256";

    static TlapsDistribution forHost() {
        return forPlatform(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static TlapsDistribution forPlatform(String osName, String osArch) {
        var os = osName.toLowerCase(Locale.ROOT);
        var architecture = switch (osArch.toLowerCase(Locale.ROOT)) {
            case "arm64", "aarch64" -> "aarch64";
            case "amd64", "x86_64" -> "x86_64";
            default -> "";
        };
        if (os.startsWith("mac") && architecture.equals("aarch64")) {
            return new TlapsDistribution("arm64-darwin");
        }
        if (os.startsWith("linux") && !architecture.isEmpty()) {
            return new TlapsDistribution(architecture + "-linux-gnu");
        }
        throw new GradleException("No bundled TLAPS distribution for " + osName + " " + osArch
                + ". Configure tlaplus.tlapsCommandLine to use a local launcher.");
    }

    String dependencyNotation(String version) {
        validateVersion(version);
        return "org.tlaplus:tlapm:" + version + ":" + classifier + "@tar.gz";
    }

    private String fileName(String version) {
        return "tlapm-" + version + "-" + classifier + ".tar.gz";
    }

    URI downloadUri(String baseUrl, String version) {
        validateVersion(version);
        var base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        if (!base.isAbsolute()
                || base.isOpaque()
                || !List.of("https", "file").contains(base.getScheme())
                || base.getUserInfo() != null
                || base.getQuery() != null
                || base.getFragment() != null) {
            throw new GradleException("tlaplus.tlapsDownloadBaseUrl must be an absolute HTTPS or file repository URL "
                    + "without credentials, a query, or a fragment.");
        }
        return base.resolve(version + "/" + fileName(version));
    }

    private static void validateVersion(String version) {
        if (!version.matches("[0-9A-Za-z][0-9A-Za-z._+-]*")) {
            throw new GradleException("Expected a versioned TLAPS release on tlapsTool. "
                    + "Use tlaplus.tlapsCommandLine for a local executable.");
        }
    }

    Path provision(
            Path archive,
            String version,
            Path tools,
            String baseUrl,
            String expectedChecksum,
            boolean offline,
            ArchiveOperations archives,
            FileSystemOperations files,
            Logger logger)
            throws IOException {
        var url = downloadUri(baseUrl, version);
        var actual = checksum(archive);
        if (expectedChecksum != null && !actual.equals(validateChecksum(expectedChecksum))) {
            throw new IOException("SHA-256 mismatch for " + url + ": expected " + expectedChecksum + ", got " + actual);
        }
        var installation = tools.resolve(version).resolve(classifier).resolve(actual);
        if (isVerified(installation)) {
            return installation.resolve("tlapm/bin/tlapm");
        }
        if (expectedChecksum == null) {
            if (offline && !url.getScheme().equals("file")) {
                throw new GradleException("No verified TLAPS installation is available offline. "
                        + "Run once online, use a file mirror, set tlapsToolSha256, or configure tlapsCommandLine.");
            }
            logger.lifecycle("Verifying TLAPS {} checksum from {}", version, url);
            expectedChecksum = url.equals(downloadUri(DEFAULT_DOWNLOAD_BASE_URL, version))
                    ? githubChecksum(version)
                    : mirrorChecksum(url);
        }
        if (!actual.equals(validateChecksum(expectedChecksum))) {
            throw new IOException("SHA-256 mismatch for " + url + ": expected " + expectedChecksum + ", got " + actual);
        }
        Files.createDirectories(installation.getParent());
        var staged = Files.createTempDirectory(installation.getParent(), "install-");
        try {
            files.copy(copy -> copy.from(archives.tarTree(archive.toFile())).into(staged));
            // tlapm finds both its standard modules and native backends relative to itself.
            for (var required : List.of(
                    "bin/tlapm",
                    "lib/tlapm/stdlib/TLAPS.tla",
                    "lib/tlapm/backends/bin/z3",
                    "lib/tlapm/backends/bin/ls4",
                    "lib/tlapm/backends/bin/ptl_to_trp")) {
                if (!Files.isRegularFile(staged.resolve("tlapm").resolve(required), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Incomplete TLAPS distribution: missing " + required);
                }
            }
            Files.writeString(staged.resolve(RECEIPT), manifest(staged));
            if (Files.exists(installation, LinkOption.NOFOLLOW_LINKS) && !isVerified(installation)) {
                files.delete(delete -> delete.delete(installation));
            }
            try {
                Files.move(staged, installation, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException | DirectoryNotEmptyException race) {
                if (!isVerified(installation)) throw race;
            }
        } finally {
            files.delete(delete -> delete.delete(staged));
        }
        return installation.resolve("tlapm/bin/tlapm");
    }

    private static boolean isVerified(Path installation) {
        try {
            var receipt = installation.resolve(RECEIPT);
            return Files.isDirectory(installation, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                    && Files.isExecutable(installation.resolve("tlapm/bin/tlapm"))
                    && Files.readString(receipt).equals(manifest(installation));
        } catch (IOException damagedCache) {
            // A damaged cache can be replaced after re-verifying the original archive.
            return false;
        }
    }

    private static String manifest(Path directory) throws IOException {
        var manifest = new StringBuilder();
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted().toList()) {
                if (Files.isSymbolicLink(path))
                    throw new IOException("Unexpected symlink in TLAPS installation: " + path);
                if (Files.isRegularFile(path) && !path.equals(directory.resolve(RECEIPT))) {
                    manifest.append(checksum(path))
                            .append(' ')
                            .append(Files.isExecutable(path) ? 'x' : '-')
                            .append(' ')
                            .append(directory.relativize(path))
                            .append('\n');
                }
            }
        }
        return manifest.toString();
    }

    private String githubChecksum(String version) throws IOException {
        var release = URI.create("https://api.github.com/repos/tlaplus/tlapm/releases/tags/" + version);
        var connection = (HttpURLConnection) openConnection(release);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        var token = System.getenv(GITHUB_TOKEN_ENV);
        if (token != null && !token.isBlank()) connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Could not read TLAPS release metadata from " + release + " (HTTP "
                        + connection.getResponseCode() + ")");
            }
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
            throw new IOException("Could not read TLAPS release metadata", failure);
        }
        if (metadata instanceof Map<?, ?> release && release.get("assets") instanceof List<?> assets) {
            for (var item : assets) {
                if (item instanceof Map<?, ?> asset
                        && fileName(version).equals(asset.get("name"))
                        && asset.get("digest") instanceof String digest
                        && digest.startsWith("sha256:")) {
                    return validateChecksum(digest.substring("sha256:".length()));
                }
            }
        }
        throw new IOException("No SHA-256 digest for " + fileName(version) + " in TLAPS release metadata");
    }

    private static String mirrorChecksum(URI archive) throws IOException {
        if (openConnection(archive) instanceof HttpURLConnection connection) {
            try {
                connection.setRequestMethod("HEAD");
                var digest = connection.getHeaderField("X-Checksum-Sha256");
                if (connection.getResponseCode() / 100 == 2 && digest != null) return validateChecksum(digest.strip());
            } finally {
                connection.disconnect();
            }
        }
        try (var input = openConnection(URI.create(archive + ".sha256")).getInputStream()) {
            return validateChecksum(new String(input.readNBytes(4096), StandardCharsets.US_ASCII)
                    .strip()
                    .split("\\s+", 2)[0]);
        }
    }

    private static String validateChecksum(String digest) throws IOException {
        if (!digest.matches("[0-9a-fA-F]{64}")) throw new IOException("Invalid SHA-256 checksum for TLAPS");
        return digest.toLowerCase(Locale.ROOT);
    }

    private static URLConnection openConnection(URI uri) throws IOException {
        var connection = uri.toURL().openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        return connection;
    }

    private static String checksum(Path path) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }
}
