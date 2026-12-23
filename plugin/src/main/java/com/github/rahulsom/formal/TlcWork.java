package com.github.rahulsom.formal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.inject.Inject;
import org.gradle.api.GradleException;
import org.gradle.api.logging.Logging;
import org.gradle.api.provider.Property;
import org.gradle.internal.logging.progress.ProgressLoggerFactory;
import org.gradle.process.ExecOperations;
import org.gradle.workers.WorkAction;
import org.gradle.workers.WorkParameters;

abstract class TlcWork implements WorkAction<TlcWork.Parameters> {
    // No-isolation work shares the plugin classloader, but cannot inject the rich console service.
    private static final ConcurrentMap<String, Batch> ACTIVE_BATCHES = new ConcurrentHashMap<>();

    interface Parameters extends WorkParameters {
        Property<TlcRun> getRun();

        Property<String> getBatchId();
    }

    private final ExecOperations execOperations;

    @Inject
    public TlcWork(ExecOperations execOperations) {
        this.execOperations = execOperations;
    }

    static String startBatch(ProgressLoggerFactory factory, int configurations) {
        var id = UUID.randomUUID().toString();
        ACTIVE_BATCHES.put(id, new Batch(factory, configurations, new AtomicInteger()));
        return id;
    }

    static void endBatch(String id) {
        ACTIVE_BATCHES.remove(id);
    }

    @Override
    public void execute() {
        var run = getParameters().getRun().get();
        var logger = Logging.getLogger(TlcWork.class);
        var batch = ACTIVE_BATCHES.get(getParameters().getBatchId().get());
        var progress = batch.factory()
                .newOperation(TlcWork.class)
                .start("Checking " + run.name(), batch.status() + " " + run.name());
        logger.info("Checking TLC configuration {}", run.name());
        try {
            Files.createDirectories(run.log().getParent());
            int status;
            try {
                status = run.run(execOperations, new TlcProgress(progress, logger, run.name(), batch::status));
            } catch (GradleException | IllegalArgumentException failure) {
                if (Thread.currentThread().isInterrupted() || VerifierProcess.interrupted(failure)) throw failure;
                Files.writeString(
                        run.log(),
                        failure + System.lineSeparator(),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
                status = 1;
            }
            if (status != 0) {
                logger.error("{} failed (exit {}). See {}", run.name(), status, run.log());
                if (Files.isRegularFile(run.log())) logger.error(Files.readString(run.log()));
                throw new GradleException(run.name() + " failed TLC verification");
            }
            logger.info("{} passed. See {}", run.name(), run.log());
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not verify " + run.name(), failure);
        } finally {
            batch.completed().incrementAndGet();
            progress.completed();
        }
    }

    private record Batch(ProgressLoggerFactory factory, int total, AtomicInteger completed) {
        String status() {
            return "TLC " + completed.get() + "/" + total;
        }
    }
}
