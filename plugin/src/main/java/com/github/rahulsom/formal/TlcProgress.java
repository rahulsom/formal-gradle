package com.github.rahulsom.formal;

import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.gradle.api.logging.Logger;
import org.gradle.internal.logging.progress.ProgressLogger;

final class TlcProgress implements Consumer<String> {
    private static final Pattern STATE_COUNTS = Pattern.compile(
            "(?<distinct>[\\d,.]+) distinct states found(?: \\([^)]*\\))?, (?<queued>[\\d,.]+) states left on queue");
    private static final String FINAL_LIVENESS = "temporal properties for the complete state space";

    private final ProgressLogger progress;
    private final Logger logger;
    private final String name;
    private final Supplier<String> prefix;
    private boolean finalLiveness;

    TlcProgress(ProgressLogger progress, Logger logger, String name, Supplier<String> prefix) {
        this.progress = progress;
        this.logger = logger;
        this.name = name;
        this.prefix = prefix;
    }

    @Override
    public void accept(String line) {
        if (line.contains(FINAL_LIVENESS) && line.startsWith("Checking ")) {
            finalLiveness = true;
            progress.progress(prefix.get() + " checking liveness | " + name);
            logger.info("TLC {}: {}", name, line);
        } else if (line.startsWith(TlcMonitor.SAMPLE)) {
            var sample = line.substring(TlcMonitor.SAMPLE.length());
            if (!finalLiveness) progress.progress(prefix.get() + " " + sample.split(" \\(", 2)[0] + " | " + name);
            logger.info("TLC {}: {}", name, line);
        } else if (line.startsWith("Progress(")) {
            var counts = STATE_COUNTS.matcher(line);
            if (counts.find()) {
                var queue = counts.group("queued") + "/" + counts.group("distinct") + " queued";
                if (!finalLiveness) progress.progress(prefix.get() + " " + queue + " | " + name);
                logger.info("TLC {}: {} [{}]", name, line, queue);
            } else {
                if (!finalLiveness) progress.progress(prefix.get() + " " + name + " " + line);
                logger.info("TLC {}: {}", name, line);
            }
        }
    }
}
