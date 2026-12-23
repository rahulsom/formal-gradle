package com.github.rahulsom.formal;

import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.management.InstanceNotFoundException;
import javax.management.ObjectName;

/** Runs TLC in its forked JVM and samples the local model-checker MBean. */
public final class TlcMonitor {
    static final String SAMPLE = "TLC sample: ";

    private TlcMonitor() {}

    /**
     * Starts the monitor and forwards the command line to TLC.
     *
     * @param arguments TLC arguments
     * @throws Throwable if TLC cannot be started or its main method fails
     */
    public static void main(String[] arguments) throws Throwable {
        var scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "TLC state monitor");
            thread.setDaemon(true);
            return thread;
        });
        try {
            var bean = new ObjectName("tlc2.tool:type=ModelChecker");
            scheduler.scheduleWithFixedDelay(() -> sample(bean), 2, 2, TimeUnit.SECONDS);
            Class.forName("tlc2.TLC").getMethod("main", String[].class).invoke(null, (Object) arguments);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        } finally {
            scheduler.shutdownNow();
        }
    }

    private static void sample(ObjectName bean) {
        try {
            var server = ManagementFactory.getPlatformMBeanServer();
            long queued = (Long) server.getAttribute(bean, "StateQueueSize");
            long distinct = (Long) server.getAttribute(bean, "DistinctStatesGenerated");
            long generated = (Long) server.getAttribute(bean, "StatesGenerated");
            // The counters are read separately while the search is advancing.
            if (distinct > 0 && queued >= 0 && queued <= distinct) {
                System.out.printf(
                        Locale.ROOT, SAMPLE + "%,d/%,d queued (%,d generated)%n", queued, distinct, generated);
            }
        } catch (InstanceNotFoundException ignored) {
            // TLC registers the MBean after parsing the model and removes it on completion.
        } catch (Exception ignored) {
            // Keep TLC's own progress messages when a distribution lacks compatible counters.
        }
    }
}
