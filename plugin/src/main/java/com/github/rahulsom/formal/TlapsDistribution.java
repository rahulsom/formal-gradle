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
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
    static final String LEGACY_TAG = "202210041448";
    static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/tlaplus/tlapm/releases/download";
    static final String GITHUB_TOKEN_ENV = "FORMAL_TLAPS_GITHUB_TOKEN";
    static final URI GITHUB_RELEASES = URI.create("https://api.github.com/repos/tlaplus/tlapm/releases/");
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
        if (isLegacy(version)) {
            requireLegacyPlatform();
            return "org.tlaplus:tlapm:" + LEGACY_TAG + ":" + classifier + "-inst@bin";
        }
        return "org.tlaplus:tlapm:" + version + ":" + classifier + "@tar.gz";
    }

    static boolean isLegacy(String version) {
        return version.equals("1.5.0") || version.equals(LEGACY_TAG);
    }

    private void requireLegacyPlatform() {
        if (!classifier.equals("x86_64-linux-gnu")) {
            throw new GradleException("TLAPS 1.5.0 provisioning supports Linux x86-64 only. "
                    + "Configure tlaplus.tlapsCommandLine for a compatible local installation.");
        }
    }

    private String fileName(String version) {
        if (isLegacy(version)) {
            requireLegacyPlatform();
            return "tlaps-1.5.0-" + classifier + "-inst.bin";
        }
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
        return base.resolve((isLegacy(version) ? LEGACY_TAG : version) + "/" + fileName(version));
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
        if (expectedChecksum == null
                && isLegacy(version)
                && url.equals(downloadUri(DEFAULT_DOWNLOAD_BASE_URL, version))) {
            // GitHub does not publish digests for these older release assets.
            expectedChecksum = "ebb7a3f271bdb564f74cb0a2767ef7b9ff7045621a9be7c50d363a03c2e6f08a";
        }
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
            if (isLegacy(version)) {
                LegacyTlaps.extract(archive, staged.resolve("tlapm"), archives, files);
            } else {
                files.copy(copy -> copy.from(archives.tarTree(archive.toFile())).into(staged));
            }
            // tlapm finds both its standard modules and native backends relative to itself.
            var library = isLegacy(version) ? "lib/tlaps/" : "lib/tlapm/";
            var backends = isLegacy(version) ? library + "bin/" : library + "backends/bin/";
            for (var required : List.of(
                    "bin/tlapm",
                    library + (isLegacy(version) ? "TLAPS.tla" : "stdlib/TLAPS.tla"),
                    backends + "z3",
                    backends + "ls4",
                    backends + "ptl_to_trp")) {
                if (!Files.isRegularFile(staged.resolve("tlapm").resolve(required), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Incomplete TLAPS distribution: missing " + required);
                }
            }
            Files.writeString(staged.resolve(RECEIPT), manifest(staged));
            try (var channel = FileChannel.open(
                            installation.resolveSibling(actual + ".lock"),
                            StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE);
                    var lock = DistributionLock.acquire(channel, "the TLAPS installation lock")) {
                if (!isVerified(installation)) {
                    files.delete(delete -> delete.delete(installation));
                    Files.move(staged, installation, StandardCopyOption.ATOMIC_MOVE);
                }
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
        return githubMetadata(GITHUB_RELEASES, version, reader -> checksumFromGitHubRelease(reader, version));
    }

    GitHubAsset githubAsset(String version, URI releasesApi) throws IOException {
        return githubMetadata(releasesApi, version, reader -> assetFromGitHubRelease(reader, version, releasesApi));
    }

    @FunctionalInterface
    private interface ReleaseReader<T> {
        T read(Reader reader) throws IOException;
    }

    private static <T> T githubMetadata(URI releasesApi, String version, ReleaseReader<T> read) throws IOException {
        var release = releasesApi.resolve("tags/" + version);
        var connection = githubConnection(release, "application/vnd.github+json");
        connection.setUseCaches(false);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Could not read TLAPS release metadata from " + release + " (HTTP "
                        + connection.getResponseCode() + ")");
            }
            try (var reader = new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)) {
                return read.read(reader);
            }
        } finally {
            connection.disconnect();
        }
    }

    String checksumFromGitHubRelease(Reader reader, String version) throws IOException {
        return assetChecksum(releaseAsset(reader, version), version);
    }

    GitHubAsset assetFromGitHubRelease(Reader reader, String version, URI releasesApi) throws IOException {
        var asset = releaseAsset(reader, version);
        if (asset.get("id") instanceof Number id && isAssetId(id.toString())) {
            return new GitHubAsset(id.toString(), assetChecksum(asset, version), releasesApi);
        }
        throw new IOException("No valid GitHub asset ID for " + fileName(version));
    }

    private Map<?, ?> releaseAsset(Reader reader, String version) throws IOException {
        Object metadata;
        try {
            metadata = new JsonSlurper().parse(reader);
        } catch (JsonException failure) {
            throw new IOException("Could not read TLAPS release metadata", failure);
        }
        if (metadata instanceof Map<?, ?> release && release.get("assets") instanceof List<?> assets) {
            for (var item : assets) {
                if (item instanceof Map<?, ?> asset && fileName(version).equals(asset.get("name"))) {
                    return asset;
                }
            }
        }
        throw new IOException("No SHA-256 digest for " + fileName(version) + " in TLAPS release metadata");
    }

    private String assetChecksum(Map<?, ?> asset, String version) throws IOException {
        if (asset.get("digest") instanceof String digest && digest.startsWith("sha256:")) {
            return validateChecksum(digest.substring("sha256:".length()));
        }
        throw new IOException("No SHA-256 digest for " + fileName(version) + " in TLAPS release metadata");
    }

    record GitHubAsset(String id, String sha256, URI releasesApi) {
        GitHubAsset(String id, String sha256) {
            this(id, sha256, GITHUB_RELEASES);
        }

        URI uri() {
            return releasesApi.resolve("assets/" + id);
        }

        void download(Path destination) throws IOException {
            var connection = githubConnection(uri(), "application/octet-stream");
            try {
                var status = connection.getResponseCode();
                if (status == HttpURLConnection.HTTP_OK) {
                    copyDownload(connection, destination);
                } else if (status == HttpURLConnection.HTTP_MOVED_TEMP) {
                    var location = connection.getHeaderField("Location");
                    var redirect = location == null ? uri() : uri().resolve(location);
                    if (location == null || !"https".equals(redirect.getScheme()) || redirect.getUserInfo() != null) {
                        throw new IOException("Invalid TLAPS asset download redirect from " + uri());
                    }
                    // The signed download URL needs no GitHub API credentials.
                    var download = (HttpURLConnection) openConnection(redirect);
                    download.setInstanceFollowRedirects(false);
                    try {
                        copyDownload(download, destination);
                    } finally {
                        download.disconnect();
                    }
                } else {
                    throw new IOException("Could not download TLAPS asset " + uri() + " (HTTP " + status + ")");
                }
            } finally {
                connection.disconnect();
            }
        }

        private static void copyDownload(HttpURLConnection connection, Path destination) throws IOException {
            var status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Could not download TLAPS archive (HTTP " + status + ")");
            }
            try (var input = connection.getInputStream()) {
                Files.copy(input, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static boolean isAssetId(String id) {
        return id.matches("[1-9][0-9]*");
    }

    private static HttpURLConnection githubConnection(URI uri, String accept) throws IOException {
        var connection = (HttpURLConnection) openConnection(uri);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", accept);
        var token = System.getenv(GITHUB_TOKEN_ENV);
        if (token != null
                && !token.isBlank()
                && "https".equals(uri.getScheme())
                && "api.github.com".equals(uri.getHost())) {
            connection.setRequestProperty("Authorization", "Bearer " + token);
        }
        return connection;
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

    static String validateChecksum(String digest) throws IOException {
        if (!digest.matches("[0-9a-fA-F]{64}")) throw new IOException("Invalid SHA-256 checksum for TLAPS");
        return digest.toLowerCase(Locale.ROOT);
    }

    private static URLConnection openConnection(URI uri) throws IOException {
        var connection = uri.toURL().openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        return connection;
    }

    static String checksum(Path path) throws IOException {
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
