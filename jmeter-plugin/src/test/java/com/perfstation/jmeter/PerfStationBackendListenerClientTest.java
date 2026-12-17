package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Collections;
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
    private final PerfStationBackendListenerClient client = new PerfStationBackendListenerClient() {
        @Override
        boolean isStartedByLocalEngine() {
            return !distributed;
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
        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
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
        assertEquals("incomplete", server.requests(ITEM + "/stop-async").get(0).body.get("status").getAsString());
    }

    @Test
    void keepsTheStatusFailed() throws Exception {
        server.batchStatuses.add(409);
        server.status = "failed";
        client.setupTest(context);
        sendSample("GET /health");
        client.teardownTest(context);

        assertFalse(server.requests(ITEM).get(1).body.has("status"));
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
