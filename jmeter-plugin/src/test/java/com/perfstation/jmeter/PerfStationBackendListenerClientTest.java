package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.visualizers.backend.BackendListenerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class PerfStationBackendListenerClientTest {

    private static final String ITEMS = "/api/v1/projects/shop/scenarios/check%20out%2F1/items";
    private static final String ITEM = ITEMS + "/" + FakePerfStation.ITEM_ID;

    private boolean distributed;
    private boolean window;
    private final List<String> dialogs = new java.util.concurrent.CopyOnWriteArrayList<>();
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
    };
    private final PrintStream standardOutput = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private FakePerfStation server;
    private BackendListenerContext context;

    @BeforeEach
    void start() throws Exception {
        System.setOut(new PrintStream(log, true));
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
    void stop() {
        System.setOut(standardOutput);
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
        server.startStatuses.add(401);

        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertEquals(1, server.requests.size());
        assertTrue(log.toString().contains("THIS TEST HAS NO TEST RUN"));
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

        assertThrows(IOException.class, () -> client.setupTest(context));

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

        IOException error = assertThrows(IOException.class, () -> client.setupTest(context));

        assertTrue(error.getMessage().contains("HTTP 401"), error.getMessage());
        assertFalse(error.getMessage().contains(FakePerfStation.API_TOKEN), error.getMessage());
        assertEquals(1, server.requests.size());
        client.teardownTest(context);
        assertEquals(1, server.requests.size());
    }
}
