package com.github.rahulsom.formal;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.inject.Inject;
import org.gradle.api.Project;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.file.FileTree;
import org.gradle.api.logging.Logging;
import org.gradle.api.resources.ReadableResource;
import org.gradle.testfixtures.ProjectBuilder;

final class ProvisioningFixture implements AutoCloseable {
    final AlliumDistribution distribution = new AlliumDistribution("fixture", "zip", "allium.exe");
    final Path root;
    final Path tools;
    final ArchiveOperations archives;
    final FileSystemOperations files;
    final AtomicInteger requests = new AtomicInteger();
    private final Project project;
    private HttpServer server;

    ProvisioningFixture(Path root) throws IOException {
        this.root = root.toRealPath();
        tools = this.root.resolve("tools");
        project = ProjectBuilder.builder().withProjectDir(this.root.toFile()).build();
        var services = project.getObjects().newInstance(ArchiveServices.class);
        archives = services.getArchives();
        files = services.getFiles();
    }

    public abstract static class ArchiveServices {
        @Inject
        public abstract ArchiveOperations getArchives();

        @Inject
        public abstract FileSystemOperations getFiles();
    }

    Path archive(String key) {
        return root.resolve(key).resolve("v" + AlliumDistribution.VERSION).resolve(distribution.fileName());
    }

    byte[] contents(String key) {
        return ("complete verified launcher " + key + "\n").getBytes(StandardCharsets.UTF_8);
    }

    void writeArchive(String key, String layout) throws Exception {
        var archive = archive(key);
        Files.createDirectories(archive.getParent());
        if (layout.equals("corrupt")) {
            Files.writeString(archive, "not an archive");
        } else {
            try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                if (layout.equals("missing")) {
                    zip.putNextEntry(new ZipEntry("bin/readme.txt"));
                    zip.write(contents(key));
                    zip.closeEntry();
                } else {
                    for (var directory :
                            layout.equals("multiple") ? new String[] {"bin", "other"} : new String[] {"bin"}) {
                        zip.putNextEntry(new ZipEntry(directory + "/" + distribution.executable()));
                        zip.write(contents(key));
                        zip.closeEntry();
                    }
                }
            }
        }
        checksum(key, true);
    }

    void checksum(String key, boolean matches) throws Exception {
        Files.writeString(Path.of(archive(key) + ".sha256"), matches ? digest(key) : "00".repeat(32));
    }

    String digest(String key) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive(key))));
    }

    Path launcher(String key) throws Exception {
        return tools.resolve(AlliumDistribution.VERSION)
                .resolve(distribution.fileName() + ".unpacked")
                .resolve(digest(key))
                .resolve(distribution.executable());
    }

    String localMirror(String key) {
        return root.resolve(key).toUri().toString();
    }

    String remoteMirror(String key) throws IOException {
        if (server == null) {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                try (exchange) {
                    var archive =
                            root.resolve(exchange.getRequestURI().getPath().substring(1));
                    exchange.getResponseHeaders()
                            .set("X-Checksum-Sha256", Files.readString(Path.of(archive + ".sha256")));
                    exchange.sendResponseHeaders(200, -1);
                }
            });
            server.start();
        }
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + key;
    }

    Path provision(String key, String mirror, boolean offline, ArchiveOperations operations) throws IOException {
        return distribution.provision(
                archive(key),
                AlliumDistribution.VERSION,
                tools,
                mirror,
                offline,
                operations,
                Logging.getLogger(ProvisioningFixture.class));
    }

    ArchiveOperations checkpoint(Runnable checkpoint) {
        return new ArchiveOperations() {
            @Override
            public FileTree zipTree(Object path) {
                return guarded(archives.zipTree(path));
            }

            @Override
            public FileTree tarTree(Object path) {
                return guarded(archives.tarTree(path));
            }

            @Override
            public ReadableResource gzip(Object path) {
                return archives.gzip(path);
            }

            @Override
            public ReadableResource bzip2(Object path) {
                return archives.bzip2(path);
            }

            private FileTree guarded(FileTree tree) {
                var visited = new AtomicBoolean();
                // Delay extraction so tests can interrupt a staged attempt without a production hook.
                return project.files(project.provider(() -> {
                            if (visited.compareAndSet(false, true)) checkpoint.run();
                            return tree;
                        }))
                        .getAsFileTree();
            }
        };
    }

    Set<Path> stagingFiles() throws IOException {
        if (!Files.exists(tools)) return Set.of();
        try (var files = Files.walk(tools)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".tmp"))
                    .collect(Collectors.toSet());
        }
    }

    @Override
    public void close() {
        if (server != null) server.stop(0);
    }
}
