package com.github.rahulsom.formal;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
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
import org.gradle.api.GradleException;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.logging.Logger;

record LeanDistribution(String classifier, String extension) {
    static final String VERSION = "4.37.1";
    static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/leanprover/lean4/releases/download";
    static final String GITHUB_TOKEN_ENV = "FORMAL_LEAN_GITHUB_TOKEN";
    private static final String RECEIPT = ".formal-lean-manifest";

    static LeanDistribution forHost() {
        return forPlatform(System.getProperty("os.name"), System.getProperty("os.arch"));
    }

    static LeanDistribution forPlatform(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String architecture = switch (osArch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x86_64";
            case "arm64", "aarch64" -> "arm64";
            default -> "";
        };
        if (architecture.isEmpty()) {
            throw new GradleException("No bundled Lean distribution for " + osName + " " + osArch
                    + ". Configure lean.commandLine to use a local launcher.");
        }
        if (os.startsWith("linux")) {
            return new LeanDistribution(architecture.equals("arm64") ? "linux_aarch64" : "linux", "zip");
        }
        if (os.startsWith("mac")) {
            return new LeanDistribution(architecture.equals("arm64") ? "darwin_aarch64" : "darwin", "zip");
        }
        if (os.startsWith("windows") && architecture.equals("x86_64")) return new LeanDistribution("windows", "zip");
        throw new GradleException("No bundled Lean distribution for " + osName + " " + osArch
                + ". Configure lean.commandLine to use a local launcher.");
    }

    String dependencyNotation(String version) {
        validateVersion(version);
        return "leanprover:lean4:" + version + ":" + classifier + "@" + extension;
    }

    String fileName(String version) {
        validateVersion(version);
        return "lean-" + version + "-" + classifier + "." + extension;
    }

    java.net.URI downloadUri(String baseUrl, String version) {
        validateVersion(version);
        var base = java.net.URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        if (!base.isAbsolute()
                || base.isOpaque()
                || !List.of("https", "file").contains(base.getScheme())
                || base.getUserInfo() != null
                || base.getQuery() != null
                || base.getFragment() != null) {
            throw new GradleException(
                    "Lean repository URL must be HTTPS or file without credentials, query, or fragment.");
        }
        return base.resolve("v" + version + "/" + fileName(version));
    }

    private static void validateVersion(String version) {
        if (!version.matches("[0-9]+(?:\\.[0-9]+){2}(?:[-+][0-9A-Za-z.-]+)?")) {
            throw new GradleException("Expected a Lean release version, got: " + version);
        }
    }

    Path provision(
            Path archive,
            String version,
            Path toolDirectory,
            ArchiveOperations archives,
            FileSystemOperations files,
            Logger logger)
            throws IOException {
        validateVersion(version);
        String checksum = archiveChecksum(archive);
        Path parent = toolDirectory.resolve(version).resolve(classifier);
        Path installation = parent.resolve(checksum);
        Files.createDirectories(parent);
        try (var channel = FileChannel.open(
                        parent.resolve(checksum + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = lock(channel)) {
            if (isComplete(installation)) return launcher(installation);
            logger.lifecycle("Installing Lean {} in {}", version, installation);
            var staged = Files.createTempDirectory(parent, "lean-install-");
            try {
                files.copy(copy -> copy.from(archives.zipTree(archive.toFile())).into(staged));
                List<Path> roots;
                try (var children = Files.list(staged)) {
                    roots = children.toList();
                }
                if (roots.size() != 1 || !Files.isDirectory(roots.get(0), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Expected one root directory in Lean distribution");
                }
                Path root = roots.get(0);
                if (!Files.isRegularFile(launcher(root), LinkOption.NOFOLLOW_LINKS)
                        || !Files.isDirectory(root.resolve("lib/lean"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Incomplete Lean distribution: missing launcher or lib/lean");
                }
                if (!isWindows()) {
                    try (var binaries = Files.list(root.resolve("bin"))) {
                        for (var binary : binaries.toList()) {
                            if (Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS)
                                    && !binary.toFile().setExecutable(true, false)
                                    && !Files.isExecutable(binary)) {
                                throw new IOException("Cannot make Lean executable: " + binary);
                            }
                        }
                    }
                }
                Files.writeString(root.resolve(RECEIPT), manifest(root));
                files.delete(delete -> delete.delete(installation));
                Files.move(root, installation, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                files.delete(delete -> delete.delete(staged));
            }
            return launcher(installation);
        }
    }

    private boolean isWindows() {
        return classifier.equals("windows");
    }

    Path launcher(Path root) {
        return root.resolve("bin").resolve(isWindows() ? "lean.exe" : "lean");
    }

    private boolean isComplete(Path root) {
        try {
            Path receipt = root.resolve(RECEIPT);
            return Files.isRegularFile(launcher(root), LinkOption.NOFOLLOW_LINKS)
                    && (isWindows() || Files.isExecutable(launcher(root)))
                    && Files.isDirectory(root.resolve("lib/lean"), LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                    && Files.readString(receipt).equals(manifest(root));
        } catch (IOException failure) {
            return false;
        }
    }

    private static String manifest(Path root) throws IOException {
        var result = new StringBuilder();
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted().toList()) {
                if (Files.isSymbolicLink(path))
                    throw new IOException("Unexpected symlink in Lean installation: " + path);
                if (Files.isRegularFile(path) && !path.equals(root.resolve(RECEIPT))) {
                    result.append(archiveChecksum(path))
                            .append(' ')
                            .append(Files.isExecutable(path) ? 'x' : '-')
                            .append(' ')
                            .append(root.relativize(path))
                            .append('\n');
                }
            }
        }
        return result.toString();
    }

    private static FileLock lock(FileChannel channel) throws IOException {
        while (true) {
            try {
                return channel.lock();
            } catch (OverlappingFileLockException overlapping) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    var failure =
                            new InterruptedIOException("Interrupted while waiting for the Lean installation lock");
                    failure.initCause(interrupted);
                    throw failure;
                }
            }
        }
    }

    static String archiveChecksum(Path archive) throws IOException {
        try {
            var digest = sha256Digest();
            try (var input = new DigestInputStream(Files.newInputStream(archive), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static java.security.MessageDigest sha256Digest() throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256");
    }
}
