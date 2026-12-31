package com.perfstation.jmeter;

import java.io.IOException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.jmeter.config.Arguments;
import javax.swing.JOptionPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import org.apache.jmeter.control.TransactionController;
import org.apache.jmeter.engine.StandardJMeterEngine;
import org.apache.jmeter.engine.util.CompoundVariable;
import org.apache.jmeter.functions.InvalidVariableException;
import org.apache.jmeter.gui.GuiPackage;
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
    /** The three parts of the shutdown time. Docker, for example, kills a process after 10 seconds. */
    private static final long SHUTDOWN_TEST_LIMIT_MS = 4_000;
    private static final long SHUTDOWN_TRANSFER_LIMIT_MS = 4_000;
    private static final long SHUTDOWN_END_RUN_LIMIT_MS = 2_000;
    /** When JMeter stops during the start of a test, there is nothing to transfer. */
    private static final long SHUTDOWN_START_LIMIT_MS = SHUTDOWN_TEST_LIMIT_MS + SHUTDOWN_TRANSFER_LIMIT_MS;
    /** Much longer than JMeter needs to stop its engine. */
    private static final long CANCEL_PAUSE_MS = 500;
    private static final int MESSAGE_COLUMNS = 60;
    /** JMeter adds the copies of a sample directly one after the other, so the first samples are sufficient. */
    private static final int MAX_CHECKED_SAMPLES = 1_000;
    private static final String NO_TEST_RUN = "PerfStation: THIS TEST HAS NO TEST RUN IN PERFSTATION. ";

    private PluginConfig config;
    private PerfStationApi api;
    private SampleMapper mapper;
    /** Null when the plugin sends the samples after the test. */
    private SampleSender sender;
    /** Null when the plugin sends the samples during the test. */
    private UploadAfterTest upload;
    /** Null when the plugin sends the samples during the test. */
    private PerfStationCli cli;
    private Thread shutdownHook;
    private boolean localEngine;
    /** The user already has the message that the test did not start. */
    private boolean cancelled;
    /** Null after the check. It does not keep the samples, because they can have large responses. */
    private Set<String> checkedSamples = new HashSet<>();
    private final AtomicBoolean finishStarted = new AtomicBoolean();
    /** Open when the test run or the file exists, or when the plugin could not create it. */
    private final CountDownLatch startEnded = new CountDownLatch(1);
    private final CountDownLatch testEnded = new CountDownLatch(1);
    private final CountDownLatch finished = new CountDownLatch(1);
    private volatile boolean shuttingDown;
    private volatile boolean stoppedEarly;
    /** PerfStation confirmed the end of the test run. */
    private volatile boolean runEnded;

    @Override
    public Arguments getDefaultParameters() {
        Arguments arguments = new Arguments();
        arguments.addArgument(PluginConfig.URL, "");
        arguments.addArgument(PluginConfig.PROJECT, "");
        arguments.addArgument(PluginConfig.SCENARIO, "");
        arguments.addArgument(PluginConfig.ENVIRONMENT, "");
        arguments.addArgument(PluginConfig.API_TOKEN, "");
        arguments.addArgument(PluginConfig.SEND, "");
        arguments.addArgument(PluginConfig.SUT_VERSION, "");
        arguments.addArgument(PluginConfig.NOTE, "");
        arguments.addArgument(PluginConfig.CA_CERT, "");
        arguments.addArgument(PluginConfig.LISTENER_URL, "");
        arguments.addArgument(PluginConfig.BATCH_SIZE, "");
        return arguments;
    }

    /**
     * This method does not throw an exception, because JMeter then does not end the listeners that it already started:
     * their files stay open, and the next test in the same window writes incomplete files. In a distributed test, an
     * exception stops the remote engines without a message to the controller: JMeter then never ends, and the engines
     * refuse the next test.
     */
    @Override
    public void setupTest(BackendListenerContext context) throws Exception {
        LastRun.clear();
        try {
            startRun(context);
        } catch (Exception e) {
            log.error("The PerfStation plugin cannot create a test run", e);
            removeShutdownHook();
            if (isStartedByLocalEngine()) {
                // The exit code of JMeter is 0 in this case.
                cancelled = true;
                alertUser("PerfStation: the test did not start. " + reason(e));
                cancelLocalTest();
                return;
            }
            alertUser(NO_TEST_RUN + "The distributed test continues. " + reason(e));
        } finally {
            startEnded.countDown();
        }
    }

    private static String reason(Exception e) {
        // The message of this exception is only the name of the host.
        return e instanceof UnknownHostException ? "The computer cannot find the server " + e.getMessage()
                : e.getMessage();
    }

    /** The test ends without a sample, and JMeter ends all its listeners in the usual way. */
    void cancelLocalTest() throws InterruptedException {
        StandardJMeterEngine.stopEngine();
        // The engine stops in a different thread. Without the pause, the first thread group possibly starts.
        Thread.sleep(CANCEL_PAUSE_MS);
    }

    private void startRun(BackendListenerContext context) throws Exception {
        config = new PluginConfig(name -> setting(context, name), System::getenv);
        localEngine = isStartedByLocalEngine();
        mapper = new SampleMapper(localEngine ? JMeterUtils.getLocalHostName() : null);
        if (config.sendMode == SendMode.AFTER_TEST) {
            cli = new PerfStationCli(config);
        } else {
            api = new PerfStationApi(config);
        }
        // Before the test run exists: somebody can stop JMeter while PerfStation creates it.
        shutdownHook = new Thread(this::finishOnShutdown, "perfstation-shutdown");
        addShutdownHook(shutdownHook);
        if (cli == null) {
            startSending();
        } else {
            upload = new UploadAfterTest(config, cli);
        }
    }

    void addShutdownHook(Thread hook) {
        Runtime.getRuntime().addShutdownHook(hook);
    }

    private void removeShutdownHook() {
        if (shutdownHook == null) {
            return;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            log.debug("The JVM stops now", e);
        }
    }

    private void startSending() throws Exception {
        try {
            api.startRun();
        } catch (IOException | RuntimeException e) {
            api.close();
            throw e;
        }
        sender = new SampleSender(api, config.batchSize, SampleSender.BUFFER_CAPACITY);
        sender.start();
        log.info("PerfStation test run: {}", api.runUrl());
    }

    /** For an empty parameter, the listener uses the JMeter property with the same name, for example the API token. */
    private String setting(BackendListenerContext context, String name) {
        String value = parameter(context, name);
        if (value.isEmpty()) {
            value = JMeterUtils.getPropDefault(name, "").trim();
            if (!value.isEmpty() && !UserSettings.isForServer(name, parameter(context, PluginConfig.URL))) {
                log.warn("The plugin does not use the JMeter property {}, because the PerfStation listener has a "
                        + "different server address than the JMeter property {}", name, PluginConfig.URL);
                value = "";
            }
        }
        return PlanSettings.isInPlan(name) ? planSetting(name, value) : value;
    }

    private String planSetting(String name, String value) {
        String replaced = value.contains("${__") ? evaluate(value).trim() : value;
        if (PlanSettings.isExpression(replaced)) {
            String message = "JMeter did not replace the expression in the parameter " + name + ": " + replaced;
            log.warn(message);
            alertUser("PerfStation: " + message);
        }
        return replaced.isEmpty() && PluginConfig.SCENARIO.equals(name) ? planName() : replaced;
    }

    /** Returns an empty text for a parameter without a value. */
    private static String parameter(BackendListenerContext context, String name) {
        String value = context.getParameter(name, "").trim();
        // JMeter does not replace a variable that somebody removed from the test plan.
        return value.equals("${" + name + "}") ? "" : value;
    }

    /** In a distributed test, JMeter does not evaluate the functions in the user-defined variables of the test plan. */
    private static String evaluate(String expression) {
        try {
            CompoundVariable function = new CompoundVariable();
            function.setParameters(expression);
            return function.execute();
        } catch (InvalidVariableException | RuntimeException e) {
            log.warn("JMeter cannot evaluate {}: {}", expression, e.toString());
            return expression;
        }
    }

    private static String planName() {
        String name = PlanName.find();
        String problem = name == null ? null : PlanName.findProblem(name);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        return name;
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

    /** For a problem: a person who uses the JMeter window does not see the console. */
    private void alertUser(String message) {
        tellUser(message);
        // At the end of the JVM, nobody can read the window.
        if (!shuttingDown && hasWindow()) {
            showInWindow(message);
        }
    }

    /** In a distributed test, this listener runs on the controller, so it can use the window too. */
    boolean hasWindow() {
        return GuiPackage.getInstance() != null;
    }

    void showInWindow(String message) {
        SwingUtilities.invokeLater(() -> {
            JOptionPane.showMessageDialog(GuiPackage.getInstance().getMainFrame(), messageText(message), "PerfStation",
                    JOptionPane.ERROR_MESSAGE);
        });
    }

    static JTextArea messageText(String message) {
        JTextArea text = new JTextArea(message, 0, MESSAGE_COLUMNS);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setEditable(false);
        text.setOpaque(false);
        // Swing knows the number of lines only when the text has a width. Without it, the window is too small.
        text.setSize(text.getPreferredSize().width, Short.MAX_VALUE);
        return text;
    }

    /** An exception from this method stops the JMeter worker and blocks the test threads. */
    @Override
    public void handleSampleResults(List<SampleResult> results, BackendListenerContext context) {
        if (sender == null && upload == null) {
            return;
        }
        for (SampleResult result : results) {
            findSecondCopy(result);
            if (upload == null) {
                sender.add(map(result));
            } else {
                addToUpload(result);
            }
        }
    }

    /**
     * With "Generate parent sample", JMeter gives the requests of a transaction only as its sub-results. In a file,
     * PerfStation finds the requests of a transaction, so it does not count them two times. For samples that it
     * receives during the test, it cannot do this.
     */
    private void addToUpload(SampleResult result) {
        upload.add(map(result));
        if (TransactionController.isFromTransactionController(result) || isInterruptedTransaction(result)) {
            for (SampleResult request : result.getSubResults()) {
                addToUpload(request);
            }
        }
    }

    /**
     * When a test ends during a transaction, JMeter gives the transaction without its message. A sampler can also have
     * no message, but it has other values, or JMeter gave its sub-results new names: "Sampler-0", "Sampler-1".
     */
    private static boolean isInterruptedTransaction(SampleResult result) {
        SampleResult[] parts = result.getSubResults();
        return parts.length > 0 && !(result.getSampleLabel() + "-0").equals(parts[0].getSampleLabel())
                && isEmpty(result.getResponseMessage()) && result.getURL() == null && isEmpty(result.getDataType())
                && isEmpty(result.getSamplerData());
    }

    private static boolean isEmpty(String text) {
        return text == null || text.isEmpty();
    }

    /** Returns null for a sample that PerfStation cannot store. */
    private Sample map(SampleResult result) {
        try {
            return mapper.map(result);
        } catch (RuntimeException e) {
            log.error("The plugin cannot read a sample", e);
            return null;
        }
    }

    /** All Backend Listeners with the same name share one queue, and each of them adds each sample to it. */
    private void findSecondCopy(SampleResult result) {
        if (checkedSamples == null) {
            return;
        }
        boolean isNew = checkedSamples.add(System.identityHashCode(result) + " " + result.getTimeStamp() + " "
                + result.getThreadName());
        if (!isNew) {
            String message = "The test plan has more than one Backend Listener with the same name. JMeter gives each "
                    + "sample to the PerfStation plugin more than one time, so the numbers in PerfStation are too "
                    + "high. Give each Backend Listener its own name.";
            log.warn(message);
            tellUser("PerfStation: " + message);
        }
        if (!isNew || checkedSamples.size() == MAX_CHECKED_SAMPLES) {
            checkedSamples = null;
        }
    }

    @Override
    public void teardownTest(BackendListenerContext context) {
        if (cancelled) {
            return;
        }
        if (sender == null && upload == null) {
            tellUser(NO_TEST_RUN + "The reason is in the JMeter log. You can upload the JTL file of this test.");
            return;
        }
        finish(false);
        removeShutdownHook();
    }

    /**
     * Without this, the test run stays in progress when somebody stops the JMeter process during the test. JMeter
     * itself does not stop the test threads, so the plugin asks it to. The test then ends in the usual way.
     */
    void finishOnShutdown() {
        long begin = System.nanoTime();
        shuttingDown = true;
        boolean isStarting = startEnded.getCount() > 0;
        if (testEnded.getCount() > 0) {
            stoppedEarly = true;
            if (localEngine) {
                tellUser("PerfStation: the test stops now. This can take some seconds.");
                stopLocalTest();
            }
        }
        if (!awaitStart(begin)) {
            return;
        }
        // Other listeners cannot start now, and JMeter then does not end the test. Such a test has no samples.
        if (localEngine && !isStarting) {
            await(testEnded, SHUTDOWN_TEST_LIMIT_MS);
        }
        long transferLimit = Math.min(SHUTDOWN_TRANSFER_LIMIT_MS, timeLeft(begin, SHUTDOWN_START_LIMIT_MS));
        if (upload == null) {
            // This limit is also for a transfer that started at the end of the test.
            sender.limitTime(transferLimit);
        }
        Thread worker = new Thread(() -> finish(true), "perfstation-finish");
        worker.setDaemon(true);
        worker.start();
        if (!await(finished, transferLimit) && upload != null) {
            // The user then gets the message with the file and the command.
            upload.stop();
        }
        if (!await(finished, SHUTDOWN_END_RUN_LIMIT_MS) && upload == null && !runEnded) {
            tellUser("PerfStation: JMeter stops now, but PerfStation did not confirm the end of the test run. "
                    + "The test run possibly stays in progress. " + api.runUrl());
        }
    }

    /** Returns false when there is no test run and no file that the plugin must end. */
    private boolean awaitStart(long begin) {
        if (startEnded.getCount() > 0) {
            if (cli != null) {
                // Nobody needs the result of the check, and the plugin deletes its files after it.
                cli.stop();
            } else if (api.cancelStart()) {
                return false;
            }
        }
        if (await(startEnded, timeLeft(begin, SHUTDOWN_START_LIMIT_MS))) {
            return sender != null || upload != null;
        }
        // For an upload after the test, the plugin does not create a test run at the start.
        if (cli == null) {
            tellUser("PerfStation: JMeter stops now, but PerfStation did not answer the request to create a test run. "
                    + "A test run without samples possibly stays in progress.");
        }
        return false;
    }

    private static long timeLeft(long begin, long limitMs) {
        return Math.max(0, limitMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
    }

    /** The threads complete their current requests. An immediate stop would add failed samples to the test run. */
    void stopLocalTest() {
        StandardJMeterEngine.stopEngine();
    }

    private static boolean await(CountDownLatch latch, long limitMs) {
        try {
            return latch.await(limitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The end of the test and the end of the JVM can be at the same time. Only the first call ends the test run.
     *
     * @param interrupted the test threads possibly still run
     */
    private void finish(boolean interrupted) {
        if (!finishStarted.compareAndSet(false, true)) {
            return;
        }
        testEnded.countDown();
        try {
            if (upload == null) {
                endRun(sender.finish(NO_PROGRESS_LIMIT_MS), interrupted);
            } else {
                finishUpload();
            }
        } finally {
            finished.countDown();
        }
    }

    private void finishUpload() {
        UploadAfterTest.Outcome outcome = shuttingDown ? upload.keepFile() : upload.upload();
        log.info("The test ended. {}", outcome.message);
        String message = "PerfStation: " + outcome.message;
        if (outcome.problem) {
            alertUser(message);
        } else {
            tellUser(message);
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
            runEnded = true;
            LastRun.save(api.itemId(), config.project, config.scenario);
            log.info("The test run ended. {}", report);
            String message = "PerfStation: " + (stoppedEarly ? "the test was stopped before its end. " : "")
                    + (report.isComplete() ? "" : "THE SAMPLES ARE NOT COMPLETE. ") + report + ". " + api.runUrl();
            if (report.isComplete()) {
                tellUser(message);
            } else {
                alertUser(message);
            }
            if (!report.isComplete() && stopFirst) {
                markIncomplete(report);
            }
        } catch (IOException e) {
            log.error("The plugin cannot end the test run", e);
            alertUser("PerfStation: the test run possibly stays in progress, because the request to end it failed. "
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
