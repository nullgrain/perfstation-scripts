package com.perfstation.jmeter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends the samples in batches from its own thread, so a slow PerfStation does not slow down the test.
 *
 * <p>It sends a batch again only when the listener did not store it for certain. The listener does not remove
 * duplicates, so a batch with an unknown result is counted as unknown and is not sent again.
 */
final class SampleSender {

    static final int BUFFER_CAPACITY = 100_000;
    /** The listener and the PerfStation proxy accept 3,048,576 bytes. */
    static final int MAX_BATCH_BYTES = 3_000_000;

    private static final Logger log = LoggerFactory.getLogger(SampleSender.class);
    private static final long FLUSH_INTERVAL_MS = 5_000;
    private static final long POLL_MS = 200;
    private static final long FIRST_RETRY_MS = 500;
    private static final long MAX_RETRY_MS = 15_000;

    private final PerfStationApi api;
    private final int batchSize;
    private final BlockingQueue<Sample> buffer;
    private final CountDownLatch finishing = new CountDownLatch(1);
    private final Thread thread = new Thread(this::run, "perfstation-sample-sender");

    // The lock of these counters is this object.
    private long received;
    private long stored;
    private long unknown;
    private int inFlight;
    private long notStorable;
    private long notBuffered;

    /** Only the sender thread uses this field. */
    private boolean lastResultUnknown;

    private volatile long noProgressLimitNanos = Long.MAX_VALUE;
    private volatile long lastProgress;
    private volatile boolean stopped;

    SampleSender(PerfStationApi api, int batchSize, int bufferCapacity) {
        this.api = api;
        this.batchSize = batchSize;
        this.buffer = new LinkedBlockingQueue<>(bufferCapacity);
        thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    /** Does not wait for the network. A null sample is a result that PerfStation cannot store. */
    synchronized void add(Sample sample) {
        received++;
        if (sample == null) {
            logSometimes(++notStorable, "they have no label or a time that is not valid");
        } else if (stopped || !buffer.offer(sample)) {
            logSometimes(++notBuffered, stopped ? "the transfer stopped" : "the buffer is full");
        }
    }

    private static void logSometimes(long count, String reason) {
        if (count == 1 || count % 10_000 == 0) {
            log.error("Samples that the plugin did not send to PerfStation: {}. Reason: {}", count, reason);
        }
    }

    /**
     * Sends all samples that are left. Gives up when the listener stores nothing for the given time.
     */
    DeliveryReport finish(long noProgressLimitMs) {
        lastProgress = System.nanoTime();
        noProgressLimitNanos = TimeUnit.MILLISECONDS.toNanos(noProgressLimitMs);
        finishing.countDown();
        try {
            while (thread.isAlive() && !noProgress()) {
                thread.join(POLL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        stopped = true;
        synchronized (this) {
            // A batch can be on its way now. Without an answer, its result is unknown.
            return new DeliveryReport(received, stored, unknown + inFlight);
        }
    }

    private void run() {
        List<Sample> batch = new ArrayList<>(batchSize);
        try {
            while (!stopped) {
                collect(batch);
                if (batch.isEmpty() && isFinishing() && buffer.isEmpty()) {
                    return;
                }
                if (!batch.isEmpty()) {
                    deliver(batch);
                    batch.clear();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            log.error("The PerfStation plugin stopped the transfer of samples", e);
        } finally {
            stopped = true;
        }
    }

    private void collect(List<Sample> batch) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FLUSH_INTERVAL_MS);
        while (batch.size() < batchSize && System.nanoTime() - deadline < 0) {
            boolean last = isFinishing();
            if (buffer.drainTo(batch, batchSize - batch.size()) == 0) {
                if (last) {
                    return;
                }
                Sample sample = buffer.poll(POLL_MS, TimeUnit.MILLISECONDS);
                if (sample != null) {
                    batch.add(sample);
                }
            }
        }
    }

    private void deliver(List<Sample> batch) throws InterruptedException {
        byte[] body = api.encodeBatch(batch);
        if (body.length > MAX_BATCH_BYTES && batch.size() > 1) {
            deliverHalves(batch);
            return;
        }
        if (lastResultUnknown && !waitForListener()) {
            log.error("PerfStation is not available. {} samples are not stored", batch.size());
            return;
        }
        boolean newToken = false;
        long retryMs = FIRST_RETRY_MS;
        while (!stopped) {
            Delivery delivery = send(body, batch.size());
            lastResultUnknown = delivery == Delivery.UNKNOWN;
            if (delivery == Delivery.UNAUTHORIZED && !newToken) {
                // The token is valid for 24 hours, so a long test needs a new one.
                delivery = renewToken();
                newToken = delivery == Delivery.STORED;
                if (newToken) {
                    continue;
                }
            }
            switch (delivery) {
                case NOT_SENT:
                    if (!waitForRetry(retryMs)) {
                        log.error("PerfStation is not available. {} samples are not stored", batch.size());
                        return;
                    }
                    retryMs = Math.min(retryMs * 2, MAX_RETRY_MS);
                    break;
                case TOO_LARGE:
                    if (batch.size() > 1) {
                        deliverHalves(batch);
                        return;
                    }
                    log.error("PerfStation did not accept 1 sample, because it is too large");
                    return;
                case RUN_CLOSED:
                    stopped = true;
                    log.error("The test run does not accept samples. The plugin does not send more samples");
                    return;
                case UNAUTHORIZED:
                case REJECTED:
                    log.error("PerfStation did not accept {} samples", batch.size());
                    return;
                default:
                    return;
            }
        }
    }

    private Delivery send(byte[] body, int samples) {
        synchronized (this) {
            inFlight = samples;
        }
        Delivery delivery = api.sendBatch(body);
        synchronized (this) {
            inFlight = 0;
            if (delivery == Delivery.STORED) {
                stored += samples;
                lastProgress = System.nanoTime();
            } else if (delivery == Delivery.UNKNOWN) {
                unknown += samples;
                log.error("It is unknown if PerfStation stored {} samples. The plugin does not send them again, "
                        + "because that can write duplicates", samples);
            }
        }
        return delivery;
    }

    private void deliverHalves(List<Sample> batch) throws InterruptedException {
        int middle = batch.size() / 2;
        deliver(batch.subList(0, middle));
        deliver(batch.subList(middle, batch.size()));
    }

    /** Each batch that is sent during an outage can get an unknown result, so wait for the end of the outage. */
    private boolean waitForListener() throws InterruptedException {
        long retryMs = FIRST_RETRY_MS;
        while (waitForRetry(retryMs)) {
            if (api.isListenerAvailable()) {
                return true;
            }
            retryMs = Math.min(retryMs * 2, MAX_RETRY_MS);
        }
        return false;
    }

    /** Returns STORED when there is a new token. The other values have the same meaning as for a batch. */
    private Delivery renewToken() {
        try {
            api.startRun();
            return Delivery.STORED;
        } catch (PerfStationApi.RunClosedException e) {
            return Delivery.RUN_CLOSED;
        } catch (PerfStationApi.RefusedException e) {
            log.error("PerfStation did not give a new ingestion token: {}", e.getMessage());
            return Delivery.REJECTED;
        } catch (IOException e) {
            log.warn("The request for a new ingestion token failed: {}", e.toString());
            return Delivery.NOT_SENT;
        }
    }

    /** Waits without a limit during the test. At the end of the test, returns false when the time is over. */
    private boolean waitForRetry(long retryMs) throws InterruptedException {
        if (isFinishing()) {
            TimeUnit.MILLISECONDS.sleep(retryMs);
        } else {
            finishing.await(retryMs, TimeUnit.MILLISECONDS);
        }
        return !noProgress();
    }

    private boolean isFinishing() {
        return finishing.getCount() == 0;
    }

    private boolean noProgress() {
        return isFinishing() && System.nanoTime() - lastProgress > noProgressLimitNanos;
    }
}
