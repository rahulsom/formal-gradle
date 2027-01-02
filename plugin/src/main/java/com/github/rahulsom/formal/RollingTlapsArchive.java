package com.github.rahulsom.formal;

import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import javax.inject.Inject;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;
import org.gradle.api.services.BuildService;
import org.gradle.api.services.BuildServiceParameters;

abstract class RollingTlapsArchive implements ValueSource<RollingTlapsArchive.Archive, RollingTlapsArchive.Parameters> {
    private static final String PROCESS_ID =
            Long.toString(ProcessHandle.current().pid());

    @Inject
    public RollingTlapsArchive() {}

    interface Parameters extends ValueSourceParameters {
        DirectoryProperty getCacheDirectory();

        Property<URI> getReleasesApi();

        Property<Boolean> getOffline();

        Property<String> getPinnedSha256();

        Property<Leases> getLeases();
    }

    record Archive(File file, String sha256) implements Serializable {}

    @Override
    public Archive obtain() {
        var distribution = TlapsDistribution.forHost();
        var directory = getParameters()
                .getCacheDirectory()
                .get()
                .getAsFile()
                .toPath()
                .resolve(TlapsDistribution.VERSION)
                .resolve(distribution.classifier());
        var offline = getParameters().getOffline().get();
        var pin = getParameters().getPinnedSha256().getOrNull();
        try {
            Files.createDirectories(directory);
            var lockPath = directory.toRealPath().resolve("cache.lock");
            // POSIX closes can release locks held by the same process. Keep all plugin classloaders
            // on the same monitor from before opening the channel until after closing it.
            synchronized (lockPath.toString().intern()) {
                try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        var lock = DistributionLock.acquire(channel, "the rolling TLAPS archive lock")) {
                    try (var abandoned = Files.newDirectoryStream(directory, "{download-*.tar.gz,latest-*.tmp}")) {
                        for (var file : abandoned) Files.deleteIfExists(file);
                    }
                    if (offline && !Files.exists(directory.resolve("latest"))) {
                        throw new IOException("No cached rolling TLAPS asset is available offline. "
                                + "Run once online or disable tlapsDirectGitHubDownload to use Gradle resolution.");
                    }
                    var asset = offline
                            ? readLatest(directory)
                            : distribution.githubAsset(
                                    TlapsDistribution.VERSION,
                                    getParameters().getReleasesApi().get());
                    var archive = resolve(directory, asset, pin, offline, asset::download);
                    getParameters().getLeases().get().retain(directory, asset.id());
                    prune(directory, asset.id());
                    return archive;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e.getMessage(), e);
        }
    }

    @FunctionalInterface
    interface Download {
        void to(Path destination) throws IOException;
    }

    // The caller holds the platform cache lock while resolving and publishing the selected asset.
    static Archive resolve(
            Path directory, TlapsDistribution.GitHubAsset asset, String pin, boolean offline, Download download)
            throws IOException {
        if (pin != null) verify(asset, TlapsDistribution.validateChecksum(pin), asset.sha256());

        var archive = directory.resolve(asset.id() + ".tar.gz");
        var cachedDigest =
                Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS) ? TlapsDistribution.checksum(archive) : null;
        if (!asset.sha256().equals(cachedDigest)) {
            if (offline) {
                if (cachedDigest == null) throw new IOException("No cached TLAPS archive for asset " + asset.id());
                verify(asset, asset.sha256(), cachedDigest);
            }
            Logging.getLogger(RollingTlapsArchive.class)
                    .lifecycle("Verifying TLAPS {} asset {}", TlapsDistribution.VERSION, asset.id());
            var staged = Files.createTempFile(directory, "download-", ".tar.gz");
            try {
                download.to(staged);
                verify(asset, asset.sha256(), TlapsDistribution.checksum(staged));
                publish(staged, archive);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        if (!offline) {
            var staged = Files.createTempFile(directory, "latest-", ".tmp");
            try {
                Files.write(staged, List.of(asset.id(), asset.sha256()));
                publish(staged, directory.resolve("latest"));
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        return new Archive(archive.toFile(), asset.sha256());
    }

    // The platform cache lock covers both taking a lease and pruning old asset IDs.
    static void prune(Path directory, String latest) throws IOException {
        var retained = new HashSet<String>();
        retained.add(latest);
        try (var leases = Files.newDirectoryStream(directory, "*.lease")) {
            for (var lease : leases) {
                var parts = lease.getFileName().toString().split("-", 3);
                // Some platforms release this JVM's locks when a second channel on the same file closes.
                if (parts.length == 3
                        && TlapsDistribution.isAssetId(parts[0])
                        && (PROCESS_ID.equals(parts[1]) || isLeased(lease))) {
                    retained.add(parts[0]);
                }
            }
        }
        try (var archives = Files.newDirectoryStream(directory, "*.tar.gz")) {
            for (var archive : archives) {
                var filename = archive.getFileName().toString();
                var id = filename.substring(0, filename.length() - ".tar.gz".length());
                if (TlapsDistribution.isAssetId(id) && !retained.contains(id)) Files.delete(archive);
            }
        }
    }

    private static boolean isLeased(Path lease) throws IOException {
        try (var channel = FileChannel.open(lease, StandardOpenOption.WRITE);
                var lock = channel.tryLock()) {
            if (lock == null) return true;
        } catch (OverlappingFileLockException activeInThisJvm) {
            return true;
        } catch (NoSuchFileException buildFinished) {
            return false;
        }
        // The build ended or exited without removing its lease.
        Files.deleteIfExists(lease);
        return false;
    }

    abstract static class Leases implements BuildService<BuildServiceParameters.None>, AutoCloseable {
        private final List<Lease> active = new ArrayList<>();

        @Inject
        public Leases() {}

        synchronized void retain(Path directory, String id) throws IOException {
            var file = Files.createTempFile(directory, id + "-" + PROCESS_ID + "-", ".lease");
            var channel = FileChannel.open(file, StandardOpenOption.WRITE);
            try {
                channel.lock();
                active.add(new Lease(file, channel));
            } catch (IOException | RuntimeException failure) {
                channel.close();
                Files.deleteIfExists(file);
                throw failure;
            }
        }

        @Override
        public synchronized void close() throws IOException {
            IOException failure = null;
            for (var lease : active) {
                try {
                    lease.channel().close();
                    Files.deleteIfExists(lease.file());
                } catch (IOException e) {
                    if (failure == null) failure = e;
                    else failure.addSuppressed(e);
                }
            }
            active.clear();
            if (failure != null) throw failure;
        }

        private record Lease(Path file, FileChannel channel) {}
    }

    private static TlapsDistribution.GitHubAsset readLatest(Path directory) throws IOException {
        var lines = Files.readAllLines(directory.resolve("latest"));
        if (lines.size() != 2 || !TlapsDistribution.isAssetId(lines.get(0))) {
            throw new IOException("Invalid cached rolling TLAPS asset metadata");
        }
        return new TlapsDistribution.GitHubAsset(lines.get(0), TlapsDistribution.validateChecksum(lines.get(1)));
    }

    private static void verify(TlapsDistribution.GitHubAsset asset, String expected, String actual) throws IOException {
        if (!expected.equals(actual)) {
            throw new IOException("SHA-256 mismatch for " + asset.uri() + ": expected " + expected + ", got " + actual);
        }
    }

    private static void publish(Path staged, Path destination) throws IOException {
        Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
