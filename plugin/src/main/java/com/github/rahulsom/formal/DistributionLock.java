package com.github.rahulsom.formal;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;

final class DistributionLock {
    private DistributionLock() {}

    static FileLock acquire(FileChannel channel, String description) throws IOException {
        while (true) {
            try {
                return channel.lock();
            } catch (OverlappingFileLockException overlapping) {
                // File locks reject overlap within a JVM, including across plugin class loaders.
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    var failure = new InterruptedIOException("Interrupted while waiting for " + description);
                    failure.initCause(interrupted);
                    throw failure;
                }
            }
        }
    }
}
