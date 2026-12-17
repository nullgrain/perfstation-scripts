package com.perfstation.jmeter;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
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
    private static final long SHUTDOWN_NO_PROGRESS_LIMIT_MS = 5_000;
    private static final long SHUTDOWN_LIMIT_MS = 10_000;
    /** The test did not complete, or the samples in PerfStation are not complete. */
    private static final String INCOMPLETE = "incomplete";

    private PerfStationApi api;
    private SampleMapper mapper;
    private SampleSender sender;
    private Thread shutdownHook;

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

    /** An exception from this method stops the test before the first sample. */
    @Override
    public void setupTest(BackendListenerContext context) throws Exception {
        try {
            startRun(context);
        } catch (Exception e) {
            // JMeter writes nothing to the console in this case, and its exit code is 0.
            tellUser("PerfStation: the test did not start. " + e.getMessage());
            log.error("The PerfStation plugin cannot create a test run", e);
            throw e;
        }
    }

    private void startRun(BackendListenerContext context) throws Exception {
        PluginConfig config = new PluginConfig(context::getParameter, System::getenv);
        api = new PerfStationApi(config);
        try {
            api.startRun();
        } catch (IOException e) {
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
    private static boolean isStartedByLocalEngine() {
        return Arrays.stream(Thread.currentThread().getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(StandardJMeterEngine.class.getName()));
    }

    private static void tellUser(String message) {
        System.out.println(message); // The console of a pipeline is often the only output that people read.
    }

    /** An exception from this method stops the JMeter worker and blocks the test threads. */
    @Override
    public void handleSampleResults(List<SampleResult> results, BackendListenerContext context) {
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
            return;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            // The JVM stops now, and the hook ends the test run.
            return;
        }
        finish(NO_PROGRESS_LIMIT_MS, false);
    }

    /** Without this, the test run stays in progress when somebody stops the JMeter process during the test. */
    private void finishOnShutdown() {
        Thread worker = new Thread(() -> finish(SHUTDOWN_NO_PROGRESS_LIMIT_MS, true), "perfstation-finish");
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(SHUTDOWN_LIMIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void finish(long noProgressLimitMs, boolean interrupted) {
        DeliveryReport report = sender.finish(noProgressLimitMs);
        try {
            if (!report.isComplete()) {
                log.error("The samples in PerfStation are not complete. {}", report);
                addNote("JMeter plugin: " + report);
            }
            // The plugin cannot know if a test that ended was successful, so it reports only a known problem.
            api.stopRun(report.isComplete() && !interrupted ? null : INCOMPLETE);
            log.info("The test run ended. {}", report);
            tellUser("PerfStation: " + (report.isComplete() ? "" : "THE SAMPLES ARE NOT COMPLETE. ") + report + ". "
                    + api.runUrl());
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

    private void addNote(String text) {
        try {
            if (!api.addNote(text)) {
                log.warn("The note of the test run has no space for the number of missing samples");
            }
        } catch (IOException e) {
            log.warn("The plugin cannot add a note to the test run: {}", e.toString());
        }
    }
}
