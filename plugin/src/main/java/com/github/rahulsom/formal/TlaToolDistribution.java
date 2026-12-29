package com.github.rahulsom.formal;

import groovy.json.JsonException;
import groovy.json.JsonSlurper;
import java.io.IOException;
import java.io.InputStreamReader;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.FileSystemOperations;

record TlaToolDistribution(String name, String classifier, String extension) {
    static final String QUINT_DOWNLOAD_BASE_URL = "https://github.com/quint-co/quint/releases/download";
    static final String APALACHE_DOWNLOAD_BASE_URL = "https://github.com/apalache-mc/apalache/releases/download";
    static final String QUINT_GITHUB_TOKEN_ENV = "FORMAL_QUINT_GITHUB_TOKEN";
    static final String APALACHE_GITHUB_TOKEN_ENV = "FORMAL_APALACHE_GITHUB_TOKEN";
    private static final String RECEIPT = ".verified-sha256";

    static TlaToolDistribution quint() {
        return quint(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static TlaToolDistribution quint(String os, String arch) {
        var architecture = switch (arch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "amd64";
            case "aarch64", "arm64" -> "arm64";
            default -> "";
        };
        var platform = os.toLowerCase(Locale.ROOT);
        var system = platform.startsWith("mac") ? "macos" : platform.startsWith("linux") ? "linux" : "pc";
        if (architecture.isEmpty()
                || (system.equals("pc") && (!platform.startsWith("windows") || !architecture.equals("amd64")))) {
            throw new GradleException(
                    "No bundled Quint distribution for " + os + " " + arch + ". Configure tlaplus.quintCommandLine.");
        }
        return new TlaToolDistribution("quint", system + "-" + architecture, system.equals("pc") ? "exe" : "bin");
    }

    static TlaToolDistribution apalache() {
        return new TlaToolDistribution("apalache", "", "zip");
    }

    String repositoryUrl() {
        return name.equals("quint") ? QUINT_DOWNLOAD_BASE_URL : APALACHE_DOWNLOAD_BASE_URL;
    }

    String group() {
        return name.equals("quint") ? "org.quint" : "org.apalache";
    }

    String artifactPattern() {
        return name.equals("quint")
                ? "v[revision]/quint-[classifier]" + (extension.equals("exe") ? ".exe" : "")
                : "v[revision]/apalache-[revision].[ext]";
    }

    String dependencyNotation(String version) {
        if (!version.matches("[0-9][0-9A-Za-z._+-]*")) {
            throw new GradleException("Expected a " + name + " release version without a leading v, got: " + version);
        }
        return group() + ":" + name + ":" + version + (classifier.isEmpty() ? "" : ":" + classifier) + "@" + extension;
    }

    static URI repositoryUri(String url) {
        var uri = URI.create(url);
        if (!uri.isAbsolute()
                || uri.isOpaque()
                || !List.of("https", "file").contains(uri.getScheme())
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new GradleException(
                    "Tool repository must be an absolute HTTPS or file URL without credentials, a query, or a fragment.");
        }
        return uri;
    }

    String fileName(String version) {
        dependencyNotation(version);
        return name.equals("quint")
                ? "quint-" + classifier + (extension.equals("exe") ? ".exe" : "")
                : "apalache-" + version + "." + extension;
    }

    URI downloadUri(String baseUrl, String version) {
        var base = repositoryUri(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        return base.resolve("v" + version + "/" + fileName(version));
    }

    List<String> provision(
            Path archive,
            String version,
            String expected,
            String baseUrl,
            boolean offline,
            Path tools,
            Path javaExecutable,
            ArchiveOperations archives,
            FileSystemOperations files)
            throws IOException {
        var source = downloadUri(baseUrl, version);
        var actual = digest(archive);
        var receipt = source + "\n" + actual + "\n";
        var key = HexFormat.of().formatHex(sha256().digest(receipt.getBytes(StandardCharsets.UTF_8)));
        var installation = tools.resolve(key);
        if (expected == null
                && !matchesReceipt(installation.resolve(RECEIPT), receipt)
                && !matchesReceipt(tools.resolve(RECEIPT), receipt)) {
            if (offline && !source.getScheme().equals("file")) {
                throw new GradleException("No verified " + name
                        + " archive checksum is available offline. Run once online, use a file mirror, or set tlaplus."
                        + name + "ToolSha256.");
            }
            expected = source.equals(downloadUri(repositoryUrl(), version))
                    ? githubChecksum(version)
                    : mirrorChecksum(source);
        }
        if (expected != null && !actual.equals(validateChecksum(expected))) {
            throw new GradleException("SHA-256 mismatch for " + name + " " + version);
        }
        Files.createDirectories(tools);
        var staged = Files.createTempDirectory(tools, "install-");
        try {
            var launcher = staged.relativize(install(archive, staged, archives, files));
            Files.writeString(staged.resolve(RECEIPT), receipt);
            try (var channel = FileChannel.open(
                            tools.resolve(key + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var lock = DistributionLock.acquire(channel, "the verifier installation lock")) {
                if (!sameInstallation(staged, installation)) {
                    files.delete(spec -> spec.delete(installation));
                    Files.move(staged, installation, StandardCopyOption.ATOMIC_MOVE);
                }
            }
            var installed = installation.resolve(launcher).toString();
            return name.equals("quint") ? List.of(installed) : List.of(javaExecutable.toString(), "-jar", installed);
        } finally {
            files.delete(spec -> spec.delete(staged));
        }
    }

    private Path install(Path archive, Path tools, ArchiveOperations archives, FileSystemOperations files)
            throws IOException {
        if (name.equals("quint")) {
            var executable = tools.resolve("quint" + (extension.equals("exe") ? ".exe" : ""));
            Files.copy(archive, executable, StandardCopyOption.REPLACE_EXISTING);
            if (!executable.toFile().setExecutable(true) && !Files.isExecutable(executable))
                throw new IOException("Cannot make Quint executable: " + executable);
            return executable;
        }
        files.copy(spec -> spec.from(archives.zipTree(archive.toFile())).into(tools));
        try (var paths = Files.walk(tools)) {
            var jars = paths.filter(path -> path.endsWith("lib/apalache.jar")).toList();
            if (jars.size() != 1) throw new IOException("Expected one lib/apalache.jar in the Apalache distribution");
            return jars.get(0);
        }
    }

    private static boolean sameInstallation(Path staged, Path installation) throws IOException {
        if (!Files.isDirectory(installation, LinkOption.NOFOLLOW_LINKS)) return false;
        try (var paths = Files.walk(staged)) {
            var candidates = paths.toList();
            for (var candidate : candidates) {
                var current = installation.resolve(staged.relativize(candidate));
                if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return false;
                } else if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isReadable(current)
                        || Files.mismatch(candidate, current) != -1
                        || (Files.isExecutable(candidate) && !Files.isExecutable(current))) {
                    return false;
                }
            }
            try (var installed = Files.walk(installation)) {
                return installed.count() == candidates.size();
            }
        }
    }

    private static boolean matchesReceipt(Path receipt, String expected) {
        try {
            return Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(receipt) <= 4096
                    && Files.readString(receipt).equals(expected);
        } catch (IOException failure) {
            return false;
        }
    }

    private String githubChecksum(String version) throws IOException {
        var repository = name.equals("quint") ? "quint-co/quint" : "apalache-mc/apalache";
        var release = URI.create("https://api.github.com/repos/" + repository + "/releases/tags/v" + version);
        var connection = (HttpURLConnection) openConnection(release);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        var token = System.getenv(name.equals("quint") ? QUINT_GITHUB_TOKEN_ENV : APALACHE_GITHUB_TOKEN_ENV);
        if (token != null && !token.isBlank()) connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Could not read " + name + " release metadata from " + release + " (HTTP "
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
            throw new IOException("Could not read " + name + " release metadata", failure);
        }
        if (metadata instanceof Map<?, ?> release && release.get("assets") instanceof List<?> assets) {
            for (var item : assets) {
                if (item instanceof Map<?, ?> asset
                        && fileName(version).equals(asset.get("name"))
                        && asset.get("digest") instanceof String checksum
                        && checksum.startsWith("sha256:")) {
                    return validateChecksum(checksum.substring("sha256:".length()));
                }
            }
        }
        throw new IOException("No SHA-256 digest for " + fileName(version) + " in " + name
                + " release metadata. Set tlaplus." + name + "ToolSha256 to provide it explicitly.");
    }

    static String mirrorChecksum(URI archive) throws IOException {
        if (openConnection(archive) instanceof HttpURLConnection connection) {
            try {
                connection.setRequestMethod("HEAD");
                var checksum = connection.getHeaderField("X-Checksum-Sha256");
                if (connection.getResponseCode() / 100 == 2 && checksum != null)
                    return validateChecksum(checksum.strip());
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

    private static String validateChecksum(String checksum) throws IOException {
        if (!checksum.matches("[0-9a-fA-F]{64}"))
            throw new IOException("Invalid SHA-256 checksum for verifier distribution");
        return checksum.toLowerCase(Locale.ROOT);
    }

    private static URLConnection openConnection(URI uri) throws IOException {
        var connection = uri.toURL().openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(60_000);
        return connection;
    }

    private static String digest(Path path) throws IOException {
        var digest = sha256();
        try (var input = Files.newInputStream(path)) {
            var buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
