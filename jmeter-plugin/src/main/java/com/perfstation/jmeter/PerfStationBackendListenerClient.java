package com.perfstation.jmeter;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.engine.StandardJMeterEngine;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.visualizers.backend.AbstractBackendListenerClient;
import org.apache.jmeter.visualizers.backend.BackendListenerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Creates a PerfStation test run, sends the JMeter samples to it, and ends it. */
public class PerfStationBackendListenerClient extends AbstractBackendListenerClient {

    private static final Logger log = LoggerFactory.getLogger(PerfStationBackendListenerClient.class);
    private static final long NO_PROGRESS_LIMIT_MS = 60_000;
    private static final long SHUTDOWN_LIMIT_MS = 10_000;
    /** The other part of the shutdown time is for the request that ends the test run. */
    private static final long SHUTDOWN_TRANSFER_LIMIT_MS = 5_000;
    private static final String NO_TEST_RUN = "PerfStation: THIS TEST HAS NO TEST RUN IN PERFSTATION. ";

    private PerfStationApi api;
    private SampleMapper mapper;
    private SampleSender sender;
    private Thread shutdownHook;
    private final AtomicBoolean finishStarted = new AtomicBoolean();
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean shuttingDown;

    @Override
    public Arguments getDefaultParameters() {
        Arguments arguments = new Arguments();
        arguments.addArgument(PluginConfig.URL, "");
        arguments.addArgument(PluginConfig.PROJECT, "");
        arguments.addArgument(PluginConfig.SCENARIO, "");
        arguments.addArgument(PluginConfig.ENVIRONMENT, "");
        arguments.addArgument(PluginConfig.API_TOKEN, "");
        arguments.addArgument(PluginConfig.SUT_VERSION, "");
        arguments.addArgument(PluginConfig.NOTE, "");
        arguments.addArgument(PluginConfig.CA_CERT, "");
        arguments.addArgument(PluginConfig.LISTENER_URL, "");
        arguments.addArgument(PluginConfig.BATCH_SIZE, String.valueOf(PluginConfig.MAX_BATCH_SIZE));
        return arguments;
    }

    /**
     * An exception from this method stops a local test before the first sample. In a distributed test, it stops the
     * remote engines without a message to the controller: JMeter then never ends, and the engines refuse the next test.
     */
    @Override
    public void setupTest(BackendListenerContext context) throws Exception {
        try {
            startRun(context);
        } catch (Exception e) {
            log.error("The PerfStation plugin cannot create a test run", e);
            if (isStartedByLocalEngine()) {
                // JMeter writes nothing to the console in this case, and its exit code is 0.
                tellUser("PerfStation: the test did not start. " + e.getMessage());
                throw e;
            }
            tellUser(NO_TEST_RUN + "The distributed test continues. " + e.getMessage());
        }
    }

    private void startRun(BackendListenerContext context) throws Exception {
        PluginConfig config = new PluginConfig(context::getParameter, System::getenv);
        api = new PerfStationApi(config);
        try {
            api.startRun();
        } catch (IOException | RuntimeException e) {
            api.close();
            throw e;
        }
        mapper = new SampleMapper(isStartedByLocalEngine() ? JMeterUtils.getLocalHostName() : null);
        sender = new SampleSender(api, config.batchSize, SampleSender.BUFFER_CAPACITY);
        sender.start();
        shutdownHook = new Thread(this::finishOnShutdown, "perfstation-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        log.info("PerfStation test run: {}", api.runUrl());
    }

    /**
     * In a distributed test, the threads are on other hosts, and a remote engine starts this listener through RMI.
     * JMeter does not give this information to a Backend Listener in a different way.
     */
    boolean isStartedByLocalEngine() {
        return Arrays.stream(Thread.currentThread().getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(StandardJMeterEngine.class.getName()));
    }

    private static void tellUser(String message) {
        System.out.println(message); // The console of a pipeline is often the only output that people read.
    }

    /** An exception from this method stops the JMeter worker and blocks the test threads. */
    @Override
    public void handleSampleResults(List<SampleResult> results, BackendListenerContext context) {
        if (sender == null) {
            return;
        }
        for (SampleResult result : results) {
            Sample sample = null;
            try {
                sample = mapper.map(result);
            } catch (RuntimeException e) {
                log.error("The plugin cannot read a sample", e);
            }
            sender.add(sample);
        }
    }

    @Override
    public void teardownTest(BackendListenerContext context) {
        if (sender == null) {
            tellUser(NO_TEST_RUN + "The reason is in the JMeter log. You can upload the JTL file of this test.");
            return;
        }
        finish(false);
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            log.debug("The JVM stops now", e);
        }
    }

    /** Without this, the test run stays in progress when somebody stops the JMeter process during the test. */
    void finishOnShutdown() {
        shuttingDown = true;
        // This limit is also for a transfer that started at the end of the test.
        sender.limitTime(SHUTDOWN_TRANSFER_LIMIT_MS);
        Thread worker = new Thread(() -> finish(true), "perfstation-finish");
        worker.setDaemon(true);
        worker.start();
        try {
            finished.await(SHUTDOWN_LIMIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The end of the test and the end of the JVM can be at the same time. Only the first call ends the test run. */
    private void finish(boolean interrupted) {
        if (!finishStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            endRun(sender.finish(NO_PROGRESS_LIMIT_MS), interrupted);
        } finally {
            finished.countDown();
        }
    }

    private void endRun(DeliveryReport report, boolean interrupted) {
        try {
            if (!report.isComplete()) {
                log.error("The samples in PerfStation are not complete. {}", report);
            }
            // When the time is short, end the test run before the note.
            boolean stopFirst = interrupted || shuttingDown;
            boolean marked = !report.isComplete() && !stopFirst && markIncomplete(report);
            // The plugin cannot know if a test that ended was successful, so it reports only a known problem.
            // After the mark, the stored value is correct: "incomplete", or "failed" from somebody else.
            boolean keepStatus = marked || report.isComplete() && !interrupted;
            api.stopRun(keepStatus ? null : PerfStationApi.INCOMPLETE);
            if (!report.isComplete() && stopFirst) {
                markIncomplete(report);
            }
            log.info("The test run ended. {}", report);
            tellUser("PerfStation: " + (interrupted ? "the test was stopped before its end. " : "")
                    + (report.isComplete() ? "" : "THE SAMPLES ARE NOT COMPLETE. ") + report + ". " + api.runUrl());
        } catch (IOException e) {
            log.error("The plugin cannot end the test run", e);
            tellUser("PerfStation: the test run possibly stays in progress, because the request to end it failed. "
                    + report + ". " + api.runUrl());
        } finally {
            try {
                api.close();
            } catch (IOException e) {
                log.debug("The HTTP client did not close", e);
            }
        }
    }

    /** Returns false when the request failed. */
    private boolean markIncomplete(DeliveryReport report) {
        try {
            if (!api.markIncomplete("JMeter plugin: " + report)) {
                log.warn("The note of the test run has no space for the number of missing samples");
            }
            return true;
        } catch (IOException e) {
            log.warn("The plugin cannot mark the test run as incomplete: {}", e.toString());
            return false;
        }
    }
}
