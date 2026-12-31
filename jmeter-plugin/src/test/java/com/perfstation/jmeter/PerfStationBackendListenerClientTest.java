package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jmeter.visualizers.backend.BackendListenerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class PerfStationBackendListenerClientTest {

    private static final String ITEMS = "/api/v1/projects/shop/scenarios/check%20out%2F1/items";
    private static final String ITEM = ITEMS + "/" + FakePerfStation.ITEM_ID;

    private boolean distributed;
    private boolean window;
    private int cancelledTests;
    private final List<String> dialogs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile Thread shutdownHook;
    /** The default is a test that does not stop in time. */
    private Runnable stopLocalTest = () -> { };
    private final PerfStationBackendListenerClient client = new PerfStationBackendListenerClient() {
        @Override
        boolean isStartedByLocalEngine() {
            return !distributed;
        }

        @Override
        boolean hasWindow() {
            return window;
        }

        @Override
        void showInWindow(String message) {
            dialogs.add(message);
        }

        @Override
        void stopLocalTest() {
            stopLocalTest.run();
        }

        @Override
        void cancelLocalTest() {
            cancelledTests++;
        }

        @Override
        void addShutdownHook(Thread hook) {
            shutdownHook = hook;
            super.addShutdownHook(hook);
        }
    };
    private final PrintStream standardOutput = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private FakePerfStation server;
    private BackendListenerContext context;

    @BeforeEach
    void start() throws Exception {
        System.setOut(new PrintStream(log, true));
        JMeterProperties.reset();
        server = new FakePerfStation();
        Arguments arguments = client.getDefaultParameters();
        set(arguments, PluginConfig.URL, server.url());
        set(arguments, PluginConfig.PROJECT, "shop");
        set(arguments, PluginConfig.SCENARIO, "check out/1");
        set(arguments, PluginConfig.ENVIRONMENT, "staging");
        set(arguments, PluginConfig.API_TOKEN, FakePerfStation.API_TOKEN);
        context = new BackendListenerContext(arguments);
    }

    @AfterEach
    void stop() throws IOException {
        if (shutdownHook != null) {
            // The end of the JVM would end a test run on a server that is closed.
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        }
        System.setOut(standardOutput);
        JMeterProperties.reset();
        server.close();
        String text = log.toString();
        standardOutput.print(text);
        assertTrue(text.contains("com.perfstation.jmeter"), "The test did not read the log");
        assertFalse(text.contains(FakePerfStation.API_TOKEN), "The log has the API token");
        assertFalse(text.contains("secret-ingestion-token"), "The log has an ingestion token");
    }

    private static void set(Arguments arguments, String name, String value) {
        arguments.removeArgument(name);
        arguments.addArgument(name, value);
    }

    private void sendSample(String label) {
        SampleResult result = SampleResult.createTestSample(1_770_001_445_123L, 1_770_001_445_200L);
        result.setSampleLabel(label);
        client.handleSampleResults(Collections.singletonList(result), context);
    }

    @Test
    void createsARunSendsSamplesAndEndsTheRun() throws Exception {
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        FakePerfStation.Request start = server.requests.get(0);
        assertEquals(ITEMS + "/start-async", start.path);
        assertEquals(FakePerfStation.API_TOKEN, start.token);
        assertEquals("staging", start.body.get("environment").getAsString());
        assertFalse(start.body.has("note"));
        assertEquals(Collections.singletonList("GET /health"), server.stored);
        FakePerfStation.Request stop = server.requests.get(server.requests.size() - 1);
        assertEquals(ITEM + "/stop-async", stop.path);
        assertNull(stop.body.get("status"));
        assertEquals(3, server.requests.size());
    }

    @Test
    void usesTheJMeterPropertiesForEmptyParameters() throws Exception {
        JMeterUtils.setProperty(PluginConfig.URL, server.url());
        JMeterUtils.setProperty(PluginConfig.API_TOKEN, FakePerfStation.API_TOKEN);
        JMeterUtils.setProperty(PluginConfig.ENVIRONMENT, "from the property");
        Arguments arguments = client.getDefaultParameters();
        set(arguments, PluginConfig.PROJECT, "shop");
        set(arguments, PluginConfig.SCENARIO, "check out/1");
        set(arguments, PluginConfig.ENVIRONMENT, "from the listener");
        context = new BackendListenerContext(arguments);
        client.setupTest(context);
        client.teardownTest(context);

        FakePerfStation.Request start = server.requests.get(0);
        assertEquals(FakePerfStation.API_TOKEN, start.token);
        assertEquals("from the listener", start.body.get("environment").getAsString());
    }

    private void change(String name, String value) {
        Arguments arguments = client.getDefaultParameters();
        context.getParameterNamesIterator().forEachRemaining(each -> set(arguments, each, context.getParameter(each)));
        set(arguments, name, value);
        context = new BackendListenerContext(arguments);
    }

    /** A test plan of version 0.1.1 on a computer that has the settings of a different server. */
    @Test
    void doesNotMixTheSettingsOfTwoServers() throws Exception {
        try (FakePerfStation other = new FakePerfStation()) {
            JMeterUtils.setProperty(PluginConfig.URL, other.url());
            JMeterUtils.setProperty(PluginConfig.LISTENER_URL, other.url());
            JMeterUtils.setProperty(PluginConfig.CA_CERT, "/missing/ca.pem");
            JMeterUtils.setProperty(PluginConfig.API_TOKEN, "at-token-of-the-other-server");
            client.setupTest(context);
            sendSample("GET /health");
            client.teardownTest(context);

            assertEquals(Collections.singletonList("GET /health"), server.stored);
            assertEquals(FakePerfStation.API_TOKEN, server.requests.get(0).token);
            assertTrue(other.requests.isEmpty());
            assertTrue(log.toString().contains("does not use the JMeter property perfstation.listener.url"));
        }
    }

    @Test
    void doesNotSendTheTokenToADifferentServer() throws Exception {
        JMeterUtils.setProperty(PluginConfig.URL, "https://other.example.com");
        JMeterUtils.setProperty(PluginConfig.API_TOKEN, "at-token-of-the-other-server");
        change(PluginConfig.API_TOKEN, "");
        // The computer that runs this test can have a token in its environment.
        client.setupTest(context);
        client.teardownTest(context);

        assertTrue(server.requests.stream().noneMatch(request -> "at-token-of-the-other-server".equals(request.token)));
        assertTrue(log.toString().contains("does not use the JMeter property perfstation.api.token"));
        assertFalse(log.toString().contains("at-token-of-the-other-server"));
    }

    /** In a distributed test, JMeter does not evaluate a function in a variable of the test plan. */
    @Test
    void evaluatesAnExpressionThatJMeterDidNotReplace() throws Exception {
        distributed = true;
        JMeterUtils.setProperty("environment", "nightly");
        change(PluginConfig.ENVIRONMENT, "${__P(environment,staging)}");
        client.setupTest(context);
        client.teardownTest(context);

        assertEquals("nightly", server.requests.get(0).body.get("environment").getAsString());
        assertFalse(log.toString().contains("JMeter did not replace"));
    }

    @Test
    void warnsAboutAnExpressionWithoutAValue() throws Exception {
        window = true;
        change(PluginConfig.ENVIRONMENT, "${host}");
        client.setupTest(context);
        client.teardownTest(context);

        assertEquals("${host}", server.requests.get(0).body.get("environment").getAsString());
        assertEquals(Collections.singletonList("PerfStation: JMeter did not replace the expression in the parameter "
                + "perfstation.environment: ${host}"), dialogs);
    }

    private FakeCli sendAfterTheTest(Path directory) throws IOException {
        return sendAfterTheTest(directory, server.url());
    }

    private FakeCli sendAfterTheTest(Path directory, String url) throws IOException {
        FakeCli cli = new FakeCli(directory);
        JMeterUtils.setProperty(PluginConfig.CLI_PATH, cli.path.toString());
        Arguments arguments = client.getDefaultParameters();
        set(arguments, PluginConfig.URL, url);
        for (String name : new String[] {PluginConfig.PROJECT, PluginConfig.SCENARIO, PluginConfig.ENVIRONMENT,
            PluginConfig.API_TOKEN}) {
            set(arguments, name, context.getParameter(name));
        }
        set(arguments, PluginConfig.SEND, "after-test");
        context = new BackendListenerContext(arguments);
        return cli;
    }

    /** Returns the message. JMeter still ends the test, and this must have no effect. */
    private String refusedStart() throws Exception {
        client.setupTest(context);
        assertEquals(1, cancelledTests);
        String text = log.toString();
        client.teardownTest(context);
        assertEquals(text, log.toString(), "The end of a test that did not start has a message");
        assertFalse(shutdownHook != null && Runtime.getRuntime().removeShutdownHook(shutdownHook),
                "The end of the JVM would stop the next test");
        return text.replaceAll("(?s).*PerfStation: the test did not start\\. ([^\\n]*).*", "$1").trim();
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void uploadsTheSamplesAfterTheTest(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        client.setupTest(context);
        sendSample("GET /health");
        sendSample("GET /cart");
        assertFalse(cli.uploaded());
        client.teardownTest(context);

        assertEquals(3, cli.file().size());
        assertTrue(cli.file().get(1).contains(",GET /health,"));
        assertEquals(FakePerfStation.API_TOKEN, cli.token());
        assertFalse(Files.exists(cli.source()), "The file stays after the upload");
        assertEquals(FakeCli.ITEM_ID, JMeterUtils.getProperty(LastRun.ID));
        assertEquals(server.url(), JMeterUtils.getProperty(LastRun.SERVER_URL));
        assertTrue(server.requests.isEmpty(), "The plugin also sent the samples during the test");
        assertTrue(log.toString().contains("PerfStation: 2 samples uploaded, 0 not uploaded. " + server.url()));
        assertTrue(dialogs.isEmpty());
    }

    private static SampleResult result(String label, SampleResult... parts) {
        SampleResult result = SampleResult.createTestSample(1_770_001_445_123L, 1_770_001_445_200L);
        result.setSampleLabel(label);
        result.setDataType(SampleResult.TEXT);
        for (SampleResult part : parts) {
            result.addSubResult(part, false);
        }
        return result;
    }

    /** A transaction with "Generate parent sample": JMeter gives the listener only this one result. */
    private static SampleResult transaction(String label, SampleResult... requests) {
        SampleResult transaction = result(label, requests);
        transaction.setResponseMessage("Number of samples in transaction : " + requests.length
                + ", number of failing samples : 0");
        transaction.setDataType("");
        return transaction;
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void uploadsTheRequestsOfATransaction(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        client.setupTest(context);
        client.handleSampleResults(Arrays.asList(
                transaction("Buy", result("Cart"), transaction("Pay", result("Card"), result("Confirm"))),
                result("Home", result("Redirect"))), context);
        client.teardownTest(context);

        List<String> labels = cli.file().stream().skip(1).map(row -> row.split(",")[2]).collect(Collectors.toList());
        assertEquals(Arrays.asList("Buy", "Cart", "Pay", "Card", "Confirm", "Home"), labels);
        assertTrue(log.toString().contains("PerfStation: 6 samples uploaded, 0 not uploaded. "));
    }

    /** For example at the end of the duration of a thread group. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void uploadsTheRequestsOfAnInterruptedTransaction(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        SampleResult transaction = transaction("Buy", result("Cart"));
        transaction.setResponseMessage("");
        client.setupTest(context);
        client.handleSampleResults(Collections.singletonList(transaction), context);
        client.teardownTest(context);

        assertEquals(3, cli.file().size());
        assertTrue(cli.file().get(2).contains(",Cart,"), cli.file().get(2));
    }

    /** For example a JSR223 Sampler with a script that removes the message and the data type. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void doesNotUploadTheSubResultsOfASamplerWithoutTexts(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        SampleResult withData = result("Script", result("Part"));
        withData.setSamplerData("the script");
        SampleResult withNewNames = result("Java");
        withNewNames.addSubResult(result("Part"));
        assertEquals("Java-0", withNewNames.getSubResults()[0].getSampleLabel());
        List<SampleResult> samples = Arrays.asList(withData, withNewNames);
        for (SampleResult sample : samples) {
            sample.setResponseMessage("");
            sample.setDataType("");
        }
        client.setupTest(context);
        client.handleSampleResults(samples, context);
        client.teardownTest(context);

        List<String> labels = cli.file().stream().skip(1).map(row -> row.split(",")[2]).collect(Collectors.toList());
        assertEquals(Arrays.asList("Script", "Java"), labels);
    }

    /** An exception here would stop the worker of JMeter. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void acceptsASampleWithoutTexts(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        SampleResult sample = result("GET /health");
        sample.setResponseMessage(null);
        sample.setDataType(null);
        client.setupTest(context);
        client.handleSampleResults(Collections.singletonList(sample), context);
        client.teardownTest(context);

        assertEquals(2, cli.file().size());
    }

    /** During the test, PerfStation would count the transaction and its requests together. */
    @Test
    void sendsOnlyTheTransactionDuringTheTest() throws Exception {
        client.setupTest(context);
        client.handleSampleResults(Collections.singletonList(transaction("Buy", result("Cart"), result("Pay"))), context);
        client.teardownTest(context);

        assertEquals(Collections.singletonList("Buy"), server.stored);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void needsAnAddressForTheCli(@TempDir Path directory) throws Exception {
        sendAfterTheTest(directory, "");
        String message = refusedStart();
        assertTrue(message.startsWith("The PerfStation CLI has no server address."), message);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void uploadsToTheAddressOfTheCli(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory, "");
        cli.saveUrl("https://saved.example.com");
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertTrue(cli.arguments().contains("--base-url=https://saved.example.com"));
        assertTrue(log.toString().contains("0 not uploaded. https://saved.example.com/project/"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void keepsTheFileWhenTheUploadFails(@TempDir Path directory) throws Exception {
        window = true;
        FakeCli cli = sendAfterTheTest(directory);
        cli.answer("exit 1");
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertTrue(Files.exists(cli.source()));
        assertTrue(dialogs.get(0).contains("The upload failed."));
        assertTrue(dialogs.get(0).contains(cli.source().toString()));
        assertNull(JMeterUtils.getProperty(LastRun.ID));
        Files.delete(cli.source());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void reportsASampleThatIsNotInTheUpload(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        client.setupTest(context);
        sendSample("GET /health");
        sendSample(" ");
        client.teardownTest(context);

        assertTrue(cli.arguments().contains("--note=JMeter plugin: 1 samples are missing"));
        assertTrue(log.toString().contains("THE SAMPLES ARE NOT COMPLETE. 1 samples uploaded, 1 not uploaded."));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void doesNotUploadATestWithoutSamples(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        client.setupTest(context);
        client.teardownTest(context);

        assertFalse(cli.uploaded());
        assertTrue(log.toString().contains("The test has no samples"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void keepsTheFileWhenTheJvmStops(@TempDir Path directory) throws Exception {
        stopLocalTest = () -> client.teardownTest(context);
        FakeCli cli = sendAfterTheTest(directory);
        client.setupTest(context);
        sendSample("GET /health");
        client.finishOnShutdown();

        assertFalse(cli.uploaded());
        String text = log.toString();
        assertTrue(text.contains("The plugin did not upload the results, because JMeter stops now."));
        Path file = Paths.get(text.replaceAll("(?s).*The results are in the file (\\S+)\\. To upload.*", "$1"));
        assertEquals(2, Files.readAllLines(file).size());
        Files.delete(file);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void deletesAFileWithoutSamplesWhenTheJvmStops(@TempDir Path directory) throws Exception {
        stopLocalTest = () -> client.teardownTest(context);
        sendAfterTheTest(directory);
        client.setupTest(context);
        Path file = Paths.get(log.toString().replaceAll("(?s).*The plugin writes the samples to (\\S+).*", "$1"));
        assertTrue(Files.exists(file));
        client.finishOnShutdown();

        assertFalse(Files.exists(file));
        assertTrue(log.toString().contains("PerfStation: The test has no samples"));
        assertFalse(log.toString().contains("To upload them"));
    }

    /** JMeter can still create samples when the plugin already writes its message. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void doesNotCountASampleAfterTheEndAsMissing(@TempDir Path directory) throws Exception {
        FakeCli script = new FakeCli(directory);
        PluginConfig config = FakePerfStation.config(server.url(), PluginConfig.CLI_PATH, script.path.toString());
        UploadAfterTest upload = new UploadAfterTest(config, new PerfStationCli(config));
        Sample sample = new Sample();
        sample.label = "GET /health";
        upload.add(sample);
        String message = upload.keepFile().message;
        upload.add(null);
        upload.add(sample);

        assertEquals(message, upload.keepFile().message);
        assertFalse(message.contains("missing"), message);
        Path file = Paths.get(message.replaceAll("(?s).*The results are in the file (\\S+)\\. To upload.*", "$1"));
        assertEquals(2, Files.readAllLines(file).size());
        Files.delete(file);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void doesNotStartATestWithoutTheCli(@TempDir Path directory) throws Exception {
        Files.delete(sendAfterTheTest(directory).path);
        String message = refusedStart();
        assertTrue(message.contains("cannot start the PerfStation CLI"), message);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void doesNotStartATestWithAValueThatTheCliRefuses(@TempDir Path directory) throws Exception {
        sendAfterTheTest(directory).answerDryRun("echo 'The note is too long.' >&2; exit 1");
        String message = refusedStart();
        assertTrue(message.contains("The note is too long."), message);
    }

    /** The JVM can end during the upload, for example in a pipeline that somebody stops. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void stopsALongUploadAtTheEndOfTheJvm(@TempDir Path directory) throws Exception {
        FakeCli cli = sendAfterTheTest(directory);
        cli.answer("exec sleep 60");
        client.setupTest(context);
        sendSample("GET /health");
        Thread end = new Thread(() -> client.teardownTest(context));
        end.start();
        for (int i = 0; i < 100 && !log.toString().contains("the upload of 1 samples starts"); i++) {
            Thread.sleep(50);
        }
        client.finishOnShutdown();

        String text = log.toString();
        assertTrue(text.contains("PerfStation: The upload failed. JMeter stops now, and the upload did not end in time."),
                text);
        Path file = Paths.get(text.replaceAll("(?s).*The results are in the file (\\S+)\\. To upload.*", "$1"));
        assertEquals(2, Files.readAllLines(file).size());
        Files.delete(file);
        end.join(5_000);
        assertFalse(end.isAlive());
    }

    @Test
    void warnsAboutBackendListenersWithTheSameName() throws Exception {
        SampleResult result = SampleResult.createTestSample(1_770_001_445_123L, 1_770_001_445_200L);
        result.setSampleLabel("GET /health");
        client.setupTest(context);
        sendSample("GET /health");
        assertFalse(log.toString().contains("the same name"));
        client.handleSampleResults(Arrays.asList(result, result), context);
        client.handleSampleResults(Arrays.asList(result, result), context);
        client.teardownTest(context);

        assertEquals(2, log.toString().split("more than one Backend Listener with the same name", -1).length - 1,
                "One line in the log and one in the console");
    }

    @Test
    void explainsAnUnknownServer() throws Exception {
        change(PluginConfig.URL, "http://perfstation.invalid");

        String message = refusedStart();
        assertTrue(message.startsWith("The computer cannot find the server perfstation.invalid"), message);
    }

    @Test
    void doesNotUseTheNameOfAMissingVariable() throws Exception {
        Arguments arguments = client.getDefaultParameters();
        set(arguments, PluginConfig.URL, server.url());
        set(arguments, PluginConfig.PROJECT, "shop");
        set(arguments, PluginConfig.SCENARIO, "check out/1");
        set(arguments, PluginConfig.API_TOKEN, FakePerfStation.API_TOKEN);
        set(arguments, PluginConfig.ENVIRONMENT, "${perfstation.environment}");
        context = new BackendListenerContext(arguments);

        assertEquals("Set the parameter perfstation.environment", refusedStart());
        assertTrue(server.requests.isEmpty());
    }

    @Test
    void savesTheEndedRunForOtherPlugins() throws Exception {
        JMeterUtils.setProperty(LastRun.JMETER_TEST_START, "1770001445123");
        client.setupTest(context);
        assertNull(JMeterUtils.getProperty(LastRun.ID));
        client.teardownTest(context);

        assertEquals(FakePerfStation.ITEM_ID, JMeterUtils.getProperty(LastRun.ID));
        assertEquals("shop", JMeterUtils.getProperty(LastRun.PROJECT));
        assertEquals("check out/1", JMeterUtils.getProperty(LastRun.SCENARIO));
        assertEquals(server.url(), JMeterUtils.getProperty(LastRun.SERVER_URL));
        assertEquals("1770001445123", JMeterUtils.getProperty(LastRun.TEST_START));
    }

    @Test
    void removesTheRunOfTheTestBefore() throws Exception {
        String[] names = {LastRun.ID, LastRun.PROJECT, LastRun.SCENARIO, LastRun.SERVER_URL, LastRun.TEST_START};
        for (String name : names) {
            JMeterUtils.setProperty(name, "old");
        }
        server.startStatuses.add(403);

        refusedStart();
        for (String name : names) {
            assertNull(JMeterUtils.getProperty(name), name);
        }
    }

    @Test
    void reportsMissingSamples() throws Exception {
        server.batchStatuses.add(500);
        server.note = "nightly";
        client.setupTest(context);
        sendSample("GET /health");
        sendSample(" ");
        client.teardownTest(context);

        FakePerfStation.Request update = server.requests(ITEM).get(1);
        assertEquals("PUT", update.method);
        assertEquals("nightly | JMeter plugin: 2 samples: 0 stored, 1 not stored, 1 unknown",
                update.body.get("note").getAsString());
        assertEquals("changed during the test", update.body.get("name").getAsString());
        assertEquals("staging", update.body.get("environment").getAsString());
        assertEquals("incomplete", update.body.get("status").getAsString());
        // The mark set the status, so the stop request keeps it.
        assertFalse(server.requests(ITEM + "/stop-async").get(0).body.has("status"));
    }

    @Test
    void keepsALongNote() throws Exception {
        server.batchStatuses.add(500);
        server.note = String.join("", Collections.nCopies(140, "n"));
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        FakePerfStation.Request update = server.requests(ITEM).get(1);
        assertEquals(server.note, update.body.get("note").getAsString());
        assertEquals("incomplete", update.body.get("status").getAsString());
        // The mark set the status, so the stop request keeps it.
        assertFalse(server.requests(ITEM + "/stop-async").get(0).body.has("status"));
    }

    @Test
    void keepsTheStatusFailed() throws Exception {
        server.batchStatuses.add(500);
        server.status = "failed";
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertFalse(server.requests(ITEM).get(1).body.has("status"));
        assertFalse(server.requests(ITEM + "/stop-async").get(0).body.has("status"));
    }

    @Test
    void marksTheRunAfterAServerError() throws Exception {
        server.batchStatuses.add(500);
        server.itemStatuses.add(503);
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertEquals(Arrays.asList("GET", "GET", "PUT"), methods(server.requests(ITEM)));
    }

    @Test
    void setsTheStatusWithTheStopRequestWhenTheMarkFailed() throws Exception {
        server.batchStatuses.add(500);
        server.itemStatuses.add(404);
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
    }

    @Test
    void endsTheRunAgainWhenAProxyAnswers() throws Exception {
        client.setupTest(context);
        sendSample("GET /health");
        server.proxyPages.add("<html>Maintenance</html>");
        client.teardownTest(context);

        assertEquals(2, server.requests(ITEM + "/stop-async").size());
        assertFalse(log.toString().contains("possibly stays in progress"), log.toString());
    }

    @Test
    void reportsARunThatOnlyAProxyEnded() throws Exception {
        client.setupTest(context);
        sendSample("GET /health");
        server.proxyPages.addAll(Collections.nCopies(3, "<html>Maintenance</html>"));
        client.teardownTest(context);

        assertTrue(log.toString().contains("PerfStation: the test run possibly stays in progress, because the request to "
                + "end it failed. 1 samples: 1 stored, 0 not stored, 0 unknown."), log.toString());
        assertFalse(log.toString().contains("The test run ended"), log.toString());
    }

    @Test
    void reportsARunWithoutAConfirmedEndWhenTheJvmStops() throws Exception {
        client.setupTest(context);
        server.stopPermits.drainPermits();
        Thread end = new Thread(() -> client.teardownTest(context));
        stopLocalTest = end::start;
        client.finishOnShutdown();

        assertTrue(log.toString().contains("PerfStation did not confirm the end of the test run. The test run possibly "
                + "stays in progress. " + server.url() + "/project/shop/"), log.toString());
        server.stopPermits.release();
        end.join();
    }

    @Test
    void endsTheTestInTheUsualWayWhenItStopsInTime() throws Exception {
        client.setupTest(context);
        sendSample("GET /health");
        stopLocalTest = () -> new Thread(() -> {
            sendSample("GET /last");
            client.teardownTest(context);
        }).start();
        client.finishOnShutdown();

        assertEquals(Arrays.asList("GET /health", "GET /last"), server.stored);
        assertEquals(1, server.requests(ITEM + "/stop-async").size());
        assertFalse(server.requests(ITEM + "/stop-async").get(0).body.has("status"));
        assertTrue(log.toString().contains("PerfStation: the test was stopped before its end. "
                + "2 samples: 2 stored, 0 not stored, 0 unknown."), log.toString());
    }

    /** Only the start: when the JVM stops at this time, JMeter does not end the listener. */
    private Thread startInBackground() {
        Thread test = new Thread(() -> {
            try {
                client.setupTest(context);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        test.start();
        return test;
    }

    @Test
    void endsARunThatPerfStationCreatesDuringTheStop() throws Exception {
        server.startPermits.drainPermits();
        Thread test = startInBackground();
        while (server.requests("/start-async").isEmpty()) {
            Thread.sleep(10);
        }
        // A copy, so that the client can remove the original from the JVM.
        Thread hook = new Thread(shutdownHook);
        hook.start();
        while (!log.toString().contains("the test stops now")) {
            Thread.sleep(10);
        }
        long begin = System.nanoTime();
        server.startPermits.release();
        hook.join();

        assertTrue(System.nanoTime() - begin < 3_000_000_000L, "The plugin waits for the end of a test without samples");
        assertEquals(1, server.requests(ITEM + "/stop-async").size(), "The JVM ends before the test run");
        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
        test.join();
        assertTrue(log.toString().contains("PerfStation: the test was stopped before its end. "
                + "0 samples: 0 stored, 0 not stored, 0 unknown."), log.toString());
    }

    /** The JVM must end in 10 seconds, also when PerfStation does not answer. */
    @Test
    void reportsARunThatPossiblyExistsAfterTheStop() throws Exception {
        server.startPermits.drainPermits();
        Thread test = startInBackground();
        while (server.requests("/start-async").isEmpty()) {
            Thread.sleep(10);
        }
        long begin = System.nanoTime();
        client.finishOnShutdown();

        assertTrue(System.nanoTime() - begin < 10_000_000_000L);
        assertTrue(log.toString().contains("PerfStation did not answer the request to create a test run. A test run "
                + "without samples possibly stays in progress."), log.toString());
        server.startPermits.release();
        test.join();
        // Here the JVM does not stop, so the test must end the sender and remove the shutdown hook.
        client.teardownTest(context);
        assertFalse(Runtime.getRuntime().removeShutdownHook(shutdownHook));
    }

    /** A computer without a connection to PerfStation. Here, the server accepts it, but does not answer the TLS client. */
    @Test
    void doesNotWaitForARunThatCannotExist() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            context = new BackendListenerContext(withUrl("https://127.0.0.1:" + silent.getLocalPort()));
            Thread test = startInBackground();
            Socket connection = silent.accept();
            long begin = System.nanoTime();
            client.finishOnShutdown();
            assertTrue(System.nanoTime() - begin < 2_000_000_000L, "The JVM waits for an answer");
            connection.close();
            // Without a pause before the next attempt.
            test.interrupt();
            test.join();
        }
        assertFalse(log.toString().contains("possibly stays in progress"), log.toString());
    }

    private Arguments withUrl(String url) {
        Arguments arguments = client.getDefaultParameters();
        context.getParameterNamesIterator()
                .forEachRemaining(name -> set(arguments, name, context.getParameter(name)));
        set(arguments, PluginConfig.URL, url);
        return arguments;
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void leavesNoFilesWhenTheJvmStopsDuringTheCheck(@TempDir Path directory, @TempDir Path temporary)
            throws Exception {
        sendAfterTheTest(directory).answerDryRun("exec sleep 60");
        String usual = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", temporary.toString());
        try {
            Thread test = startInBackground();
            while (!Files.exists(directory.resolve("check"))) {
                Thread.sleep(10);
            }
            assertEquals(3, temporary.toFile().list().length);
            client.finishOnShutdown();

            assertEquals(Collections.emptyList(), Arrays.asList(temporary.toFile().list()));
            test.join(5_000);
            assertFalse(test.isAlive());
        } finally {
            System.setProperty("java.io.tmpdir", usual);
        }
        assertTrue(log.toString().contains("PerfStation: the test did not start. Somebody stopped JMeter during the "
                + "check of the settings."), log.toString());
        assertFalse(log.toString().contains("possibly stays in progress"));
    }

    @Test
    void doesNotStopADistributedTest() throws Exception {
        distributed = true;
        stopLocalTest = () -> {
            throw new AssertionError("The test threads are on other hosts");
        };
        client.setupTest(context);
        sendSample("GET /health");
        client.finishOnShutdown();

        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
    }

    @Test
    void doesNotReportSamplesAfterTheStopAsMissing() throws Exception {
        client.setupTest(context);
        sendSample("GET /health");
        client.finishOnShutdown();
        sendSample("GET /later");

        assertEquals(Collections.singletonList("GET /health"), server.stored);
        assertEquals(0, server.requests(ITEM).size());
        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
        assertTrue(log.toString().contains("PerfStation: the test was stopped before its end. "
                + "1 samples: 1 stored, 0 not stored, 0 unknown."), log.toString());
    }

    @Test
    void endsTheRunBeforeTheNoteWhenTheJvmStops() throws Exception {
        server.batchStatuses.add(500);
        client.setupTest(context);
        sendSample("GET /health");
        client.finishOnShutdown();
        client.teardownTest(context);

        assertStoppedBeforeTheNote();
    }

    @Test
    void endsTheRunBeforeTheNoteWhenTheJvmStopsDuringTheFinalTransfer() throws Exception {
        server.batchPermits.drainPermits();
        client.setupTest(context);
        sendSample("GET /health");
        Thread teardown = new Thread(() -> client.teardownTest(context));
        teardown.start();
        while (server.requests("/log-samples").isEmpty()) {
            Thread.sleep(10);
        }
        client.finishOnShutdown();
        teardown.join();

        assertStoppedBeforeTheNote();
    }

    @Test
    void doesNotMarkACompleteTestWhenTheJvmStopsDuringTheFinalTransfer() throws Exception {
        server.batchPermits.drainPermits();
        client.setupTest(context);
        sendSample("GET /health");
        Thread teardown = new Thread(() -> client.teardownTest(context));
        teardown.start();
        while (server.requests("/log-samples").isEmpty() || teardown.getState() != Thread.State.TIMED_WAITING) {
            Thread.sleep(10);
        }
        Thread hook = new Thread(client::finishOnShutdown);
        hook.start();
        server.batchPermits.release();
        hook.join();
        teardown.join();

        assertEquals(1, server.requests(ITEM + "/stop-async").size());
        assertFalse(server.requests(ITEM + "/stop-async").get(0).body.has("status"));
    }

    private void assertStoppedBeforeTheNote() {
        List<FakePerfStation.Request> last = server.requests.subList(server.requests.size() - 3, server.requests.size());
        assertEquals(Arrays.asList("POST", "GET", "PUT"), methods(last));
        assertEquals(ITEM + "/stop-async", last.get(0).path);
        assertEquals("incomplete", last.get(0).body.get("status").getAsString());
        assertEquals(1, server.requests(ITEM + "/stop-async").size());
    }

    private static List<String> methods(List<FakePerfStation.Request> requests) {
        return requests.stream().map(request -> request.method).collect(Collectors.toList());
    }

    @Test
    void continuesADistributedTestWithoutARun() throws Exception {
        distributed = true;
        window = true;
        server.startStatuses.add(401);

        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertEquals(1, server.requests.size());
        assertEquals(0, cancelledTests);
        assertTrue(log.toString().contains("THIS TEST HAS NO TEST RUN"));
        assertEquals(1, dialogs.size());
        assertTrue(dialogs.get(0).contains("The distributed test continues. "), dialogs.get(0));
    }

    @Test
    void repeatsTheSameStartRequestAfterAServerError() throws Exception {
        server.startStatuses.add(503);
        client.setupTest(context);
        client.teardownTest(context);

        assertEquals(2, server.requests("/start-async").size());
        assertEquals(server.requests.get(0).body, server.requests.get(1).body);
    }

    @Test
    void showsAStartErrorInTheWindow() throws Exception {
        window = true;
        server.startStatuses.add(401);

        refusedStart();

        assertEquals(1, dialogs.size());
        assertTrue(dialogs.get(0).startsWith("PerfStation: the test did not start. "), dialogs.get(0));
        assertTrue(dialogs.get(0).contains("HTTP 401"), dialogs.get(0));
        assertFalse(dialogs.get(0).contains(FakePerfStation.API_TOKEN), dialogs.get(0));
    }

    @Test
    void showsMissingSamplesInTheWindow() throws Exception {
        window = true;
        server.batchStatuses.add(500);
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertEquals(1, dialogs.size());
        assertTrue(dialogs.get(0).contains("THE SAMPLES ARE NOT COMPLETE. 1 samples: 0 stored"), dialogs.get(0));
    }

    @Test
    void showsNoWindowForACompleteTest() throws Exception {
        window = true;
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertEquals(Collections.emptyList(), dialogs);
    }

    @Test
    void showsNoWindowAtTheEndOfTheJvm() throws Exception {
        window = true;
        server.batchStatuses.add(500);
        client.setupTest(context);
        sendSample("GET /health");
        client.finishOnShutdown();

        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
        assertEquals(Collections.emptyList(), dialogs);
    }

    @Test
    void failsWithoutARunAndWithoutTheTokenInTheMessage() throws Exception {
        server.startStatuses.add(401);

        String message = refusedStart();

        assertTrue(message.contains("HTTP 401"), message);
        assertFalse(message.contains(FakePerfStation.API_TOKEN), message);
        assertEquals(1, server.requests.size());
    }
}
