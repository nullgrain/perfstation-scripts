package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class SampleSenderTest {

    private static final long LIMIT_MS = 3_000;

    private FakePerfStation server;
    private PerfStationApi api;
    private SampleSender sender;

    @BeforeEach
    void startRun() throws Exception {
        server = new FakePerfStation();
        api = new PerfStationApi(server.config());
        api.startRun();
        sender = new SampleSender(api, 500, 10_000);
    }

    @AfterEach
    void close() throws Exception {
        api.close();
        server.close();
    }

    private void add(int count) {
        IntStream.range(0, count).forEach(i -> sender.add(sample("sample " + i)));
    }

    private static List<String> labels(int from, int to) {
        return IntStream.range(from, to).mapToObj(i -> "sample " + i).collect(Collectors.toList());
    }

    private static Sample sample(String label) {
        Sample sample = new Sample();
        sample.timestamp = 1_770_001_445_123L;
        sample.label = label;
        return sample;
    }

    private static void assertReport(DeliveryReport report, long stored, long notStored, long unknown) {
        assertEquals(Arrays.asList(stored, notStored, unknown),
                Arrays.asList(report.stored, report.notStored(), report.unknown), report.toString());
        assertEquals(notStored == 0 && unknown == 0, report.isComplete());
    }

    private List<Integer> batchSizes() {
        return server.requests("/log-samples").stream()
                .map(request -> request.body.getAsJsonArray("samples").size())
                .filter(size -> size > 0).collect(Collectors.toList());
    }

    @Test
    void sendsAllSamplesInBatches() {
        add(1234);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 1234, 0, 0);
        assertEquals(Arrays.asList(500, 500, 234), batchSizes());
        assertEquals(labels(0, 1234), server.stored);
        FakePerfStation.Request batch = server.requests("/log-samples").get(0);
        assertEquals(FakePerfStation.ingestionToken(1), batch.token);
        assertEquals(FakePerfStation.ITEM_ID, batch.body.get("itemId").getAsString());
    }

    @Test
    void sendsNoRequestWithoutSamples() {
        sender.start();
        assertReport(sender.finish(LIMIT_MS), 0, 0, 0);
        assertEquals(Collections.emptyList(), batchSizes());
    }

    @Test
    void sendsASmallBatchDuringTheTest() throws Exception {
        sender.start();
        add(3);
        while (server.stored.size() < 3) {
            Thread.sleep(50);
        }
        assertReport(sender.finish(LIMIT_MS), 3, 0, 0);
    }

    @Test
    void sendsABatchAgainWhenTheListenerWasNotAvailable() throws Exception {
        // The client has no open connection to this listener. A connection that the server closes at the same time as
        // the client writes to it gives an unknown result.
        FakePerfStation listener = new FakePerfStation();
        listener.close();
        try (PerfStationApi other = new PerfStationApi(
                FakePerfStation.config(server.url(), PluginConfig.LISTENER_URL, listener.url()))) {
            other.startRun();
            sender = new SampleSender(other, 500, 10_000);
            sender.start();
            add(700);
            Thread.sleep(700);
            listener = new FakePerfStation(listener.port());

            assertReport(sender.finish(10_000), 700, 0, 0);
            assertEquals(labels(0, 700), listener.stored);
        } finally {
            listener.close();
        }
    }

    @Test
    void doesNotUseAConnectionThatTheServerClosed() throws Exception {
        server.closeConnections = true;
        sender.start();
        add(500);
        while (server.stored.size() < 500) {
            Thread.sleep(20);
        }
        Thread.sleep(200);
        add(500);
        assertReport(sender.finish(LIMIT_MS), 1000, 0, 0);
    }

    @Test
    void givesUpWhenTheListenerStaysUnavailable() {
        server.close();
        add(700);
        sender.start();
        assertReport(sender.finish(1_000), 0, 700, 0);
    }

    @ParameterizedTest
    @ValueSource(ints = {FakePerfStation.CLOSE_WITHOUT_ANSWER, 408, 500, 502, 504})
    void doesNotRepeatABatchWithAnUnknownResult(int status) {
        server.batchStatuses.add(status);
        add(700);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 200, 0, 500);
        assertEquals(Arrays.asList(500, 1, 199), batchSizes());
    }

    @Test
    void losesOnlyOneBatchWhenAProxyHasNoListener() {
        server.batchStatuses.addAll(Arrays.asList(502, 502, 502));
        add(1200);
        sender.start();

        assertReport(sender.finish(10_000), 700, 0, 500);
        assertEquals(Arrays.asList(500, 1, 499, 200), batchSizes());
        assertEquals(7, server.requests("/log-samples").size());
    }

    /** A proxy can show its maintenance page with HTTP 200. Then the listener did not store the batch. */
    @ParameterizedTest
    @ValueSource(ints = {200, 204})
    void waitsForTheListenerWhenAProxyAnswersInItsPlace(int status) {
        server.batchStatuses.addAll(Arrays.asList(status, status, status));
        add(1200);
        sender.start();

        assertReport(sender.finish(10_000), 700, 500, 0);
        assertEquals(Arrays.asList(500, 1, 499, 200), batchSizes());
        assertEquals(7, server.requests("/log-samples").size());
    }

    @Test
    void risksOneSampleAtATimeWhenOnlyTheDatabaseIsNotAvailable() {
        // The listener refuses a request without samples before it uses the database.
        server.batchStatuses.addAll(Arrays.asList(500, 400, 500, 400, 500, 400));
        add(1200);
        sender.start();

        assertReport(sender.finish(10_000), 698, 0, 502);
        assertEquals(Arrays.asList(500, 1, 1, 1, 497, 200), batchSizes());
    }

    @Test
    void endsInTimeWhenTheTestStillAddsSamples() throws Exception {
        server.batchDelayMs = 50;
        sender.start();
        Thread load = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                add(1);
                LockSupport.parkNanos(1_000_000);
            }
        });
        load.start();
        Thread.sleep(500);

        sender.limitTime(5_000);
        long start = System.nanoTime();
        DeliveryReport report = sender.finish(60_000);

        load.interrupt();
        load.join();
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000);
        assertEquals(server.stored.size(), report.stored);
        // The samples after the stop are not missing samples of the test run.
        assertTrue(report.isComplete(), report.toString());
    }

    @Test
    void reportsABatchWithoutAnAnswerAsUnknown() throws Exception {
        allowBatches(1);
        add(1_700);
        sender.start();
        waitForBatches(2);
        sender.limitTime(300);

        assertReport(sender.finish(60_000), 500, 700, 500);
    }

    @Test
    void startsNoRequestAfterTheTimeLimit() throws Exception {
        // An unknown batch, an answer of the available listener, and then one sample that is not accepted.
        server.batchStatuses.addAll(Arrays.asList(500, 400));
        server.batchStatuses.addAll(Collections.nCopies(100, 429));
        add(1_200);
        sender.start();

        waitForBatches(2);
        sender.limitTime(200);

        waitForTheEndOfTheSender();
        assertReport(sender.finish(LIMIT_MS), 0, 700, 500);
        // On a slow computer, the plugin can send the one sample again before the limit, but never the others.
        assertEquals(Collections.singleton(1), new HashSet<>(batchSizes().subList(1, batchSizes().size())));
    }

    @Test
    void doesNotStayInAPauseAfterTheReport() throws Exception {
        server.close();
        add(1);
        sender.start();
        sender.finish(4_000); // The pause is 4 seconds at this time.

        long start = System.nanoTime();
        waitForTheEndOfTheSender();
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_000);
    }

    @Test
    void sendsABatchAgainAfterTooManyRequests() {
        server.batchStatuses.addAll(Arrays.asList(429, 429));
        add(10);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 10, 0, 0);
        assertEquals(Arrays.asList(10, 10, 10), batchSizes());
    }

    @Test
    void stopsWhenSomebodyDeletedTheRun() {
        server.batchStatuses.add(403);
        server.itemId = "00000000-0000-4000-8000-000000000002";
        add(1_200);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 0, 1_200, 0);
        // PerfStation created a new test run, so the plugin must end it.
        FakePerfStation.Request stop = server.requests("/stop-async").get(0);
        assertTrue(stop.path.contains(server.itemId), stop.path);
        assertEquals("incomplete", stop.body.get("status").getAsString());
        assertEquals(1, batchSizes().size());
    }

    @Test
    void stopsWhenTheRunGetsNoNewToken() {
        server.batchStatuses.add(403);
        server.withoutToken = true;
        add(1_200);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 0, 1_200, 0);
        assertEquals(0, server.requests("/stop-async").size());
    }

    @Test
    void getsANewTokenAfterAServerError() {
        server.batchStatuses.add(403);
        server.startStatuses.add(503);
        add(10);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 10, 0, 0);
        assertEquals(3, server.requests("/start-async").size());
    }

    private void allowBatches(int count) {
        server.batchPermits.drainPermits();
        server.batchPermits.release(count);
    }

    private void waitForBatches(int count) throws InterruptedException {
        while (batchSizes().size() < count) {
            Thread.sleep(10);
        }
    }

    private static void waitForTheEndOfTheSender() throws InterruptedException {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("perfstation-sample-sender")) {
                thread.join();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 415, 302})
    void countsARejectedBatchAndContinues(int status) {
        server.batchStatuses.add(status);
        add(700);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 200, 500, 0);
    }

    @Test
    void getsANewTokenForTheSameRun() {
        server.batchStatuses.add(403);
        add(10);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 10, 0, 0);
        List<FakePerfStation.Request> starts = server.requests("/start-async");
        assertEquals(starts.get(0).body, starts.get(1).body);
        assertEquals(FakePerfStation.ingestionToken(2), server.requests("/log-samples").get(1).token);
    }

    @Test
    void asksForOnlyOneNewTokenForABatch() {
        server.batchStatuses.addAll(Arrays.asList(403, 403));
        add(10);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 0, 10, 0);
        assertEquals(2, server.requests("/start-async").size());
    }

    @Test
    void dividesABatchThatIsTooLargeForAProxy() {
        server.maxBatchSamples = 200;
        add(500);
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 500, 0, 0);
        assertEquals(labels(0, 500), server.stored);
    }

    @Test
    void dividesABatchThatIsTooLargeForTheListener() {
        String text = String.join("", Collections.nCopies(SampleMapper.MAX_TEXT_LENGTH, "€"));
        for (int i = 0; i < 500; i++) {
            Sample sample = sample("sample " + i);
            sample.failureMessage = text;
            sender.add(sample);
        }
        sender.start();

        assertReport(sender.finish(LIMIT_MS), 500, 0, 0);
        assertFalse(batchSizes().contains(500));
    }

    @Test
    void stopsWhenTheRunIsClosed() throws Exception {
        server.batchStatuses.add(409);
        add(1200);
        sender.start();
        while (batchSizes().isEmpty()) {
            Thread.sleep(20);
        }
        assertReport(sender.finish(LIMIT_MS), 0, 1200, 0);
        assertEquals(1, batchSizes().size());
    }

    @Test
    void countsSamplesThatDoNotFitInTheBuffer() {
        add(10_005);
        sender.start();
        assertReport(sender.finish(LIMIT_MS), 10_000, 5, 0);
    }

    @Test
    void countsASampleThatPerfStationCannotStore() {
        add(1);
        sender.add(null);
        sender.start();
        assertReport(sender.finish(LIMIT_MS), 1, 1, 0);
    }

    @Test
    void sendsEachSampleOnceWithManyThreads() throws Exception {
        sender.start();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            int first = t * 2000;
            Thread thread = new Thread(() -> labels(first, first + 2000).forEach(l -> sender.add(sample(l))));
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertReport(sender.finish(LIMIT_MS), 8000, 0, 0);
        assertEquals(8000, server.stored.stream().distinct().count());
        assertTrue(server.stored.containsAll(labels(0, 8000)));
    }
}
