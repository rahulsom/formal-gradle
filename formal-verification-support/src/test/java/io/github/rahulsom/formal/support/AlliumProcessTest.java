package io.github.rahulsom.formal.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class AlliumProcessTest {
    @TempDir
    Path directory;

    @Test
    void rejectsAProcessThatCannotStart() {
        assertThatThrownBy(() -> AlliumCli.run(
                        directory.resolve("missing-executable"),
                        "check",
                        directory.resolve("Model.allium"),
                        directory.resolve("report.json")))
                .isInstanceOf(IOException.class);
    }

    @Test
    @Timeout(20)
    void cancellationKillsTheChildAndPreservesInterruption() throws Exception {
        var jar = directory.resolve("waiting.jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, WaitingProcess.class.getName());
        var entry = WaitingProcess.class.getName().replace('.', '/') + ".class";
        try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest);
                var input = getClass().getClassLoader().getResourceAsStream(entry)) {
            assertThat(input).isNotNull();
            out.putNextEntry(new JarEntry(entry));
            input.transferTo(out);
            out.closeEntry();
        }
        var java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java");
        var report = directory.resolve("report.json");
        var stopped = new CompletableFuture<Boolean>();
        var worker = new Thread(() -> {
            try {
                AlliumCli.run(java, "-jar", jar, report);
                stopped.completeExceptionally(new AssertionError("Cancelled process returned normally"));
            } catch (InterruptedException expected) {
                stopped.complete(Thread.currentThread().isInterrupted());
            } catch (Throwable failure) {
                stopped.completeExceptionally(failure);
            }
        });
        ProcessHandle child = null;
        try {
            worker.start();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String pid = "";
            while (System.nanoTime() < deadline) {
                if (Files.exists(report)) pid = Files.readString(report).strip();
                if (pid.matches("[0-9]+")) break;
                Thread.sleep(10);
            }
            assertThat(pid).as("Child never became ready").matches("[0-9]+");
            child = ProcessHandle.of(Long.parseLong(pid)).orElseThrow();
            worker.interrupt();
            assertThat(stopped.get(5, TimeUnit.SECONDS)).isTrue();
            child.onExit().get(5, TimeUnit.SECONDS);
            assertThat(child.isAlive()).isFalse();
        } finally {
            worker.interrupt();
            if (child != null && child.isAlive()) child.destroyForcibly();
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
        }
    }

    public static final class WaitingProcess {
        public static void main(String[] args) throws Exception {
            System.out.println(ProcessHandle.current().pid());
            System.out.flush();
            Thread.sleep(60000);
        }
    }
}
