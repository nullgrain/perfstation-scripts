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
    /** The test threads can create samples until the JVM ends. These samples are not a part of the test run. */
    private long afterStop;

    /** The pause before the next batch. Not zero when the last answer shows an outage. Only the sender thread uses it. */
    private long outagePauseMs;

    private volatile long noProgressLimitNanos = Long.MAX_VALUE;
    private volatile long lastProgress;
    /** Null when there is no limit. */
    private volatile Long deadline;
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
        if (deadline != null) {
            afterStop++;
            return;
        }
        received++;
        if (sample == null) {
            logSometimes(++notStorable, "they have no label or a time that is not valid");
        } else if (stopped) {
            logSometimes(++notBuffered, "the transfer stopped");
        } else if (!buffer.offer(sample)) {
            logSometimes(++notBuffered, "the buffer is full");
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
            while (thread.isAlive() && !isTimeOver()) {
                thread.join(POLL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (this) {
            stopped = true;
            if (afterStop > 0) {
                log.info("Samples that JMeter created after the stop, and that are not in the test run: {}", afterStop);
            }
            // Do not leave the thread in a pause: the caller closes the HTTP client now.
            thread.interrupt();
            // A batch can be on its way now. Without an answer, its result is unknown.
            return new DeliveryReport(received, stored, unknown + inFlight);
        }
    }

    /**
     * For the end of the JVM, when the test threads possibly still run. New samples are not sent and not counted, because
     * the buffer would not become empty. The transfer ends after the given time, also when the listener still stores samples.
     */
    void limitTime(long limitMs) {
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs);
    }

    private void run() {
        List<Sample> batch = new ArrayList<>(batchSize);
        try {
            while (!isStopped()) {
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
        long flushTime = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FLUSH_INTERVAL_MS);
        while (batch.size() < batchSize && System.nanoTime() - flushTime < 0) {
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

    /**
     * After an unknown result or an answer from a different server, sends one sample at a time until the listener gives
     * a clear answer. The listener can be available while its database is not, and then each batch gets an unknown
     * result.
     */
    private void deliver(List<Sample> batch) throws InterruptedException {
        int next = 0;
        while (outagePauseMs > 0 && next < batch.size()) {
            if (!waitForListener()) {
                log.error("PerfStation is not available. {} samples are not stored", batch.size() - next);
                return;
            }
            transfer(batch.subList(next, next + 1));
            next++;
        }
        if (next < batch.size()) {
            transfer(batch.subList(next, batch.size()));
        }
    }

    private void transfer(List<Sample> batch) throws InterruptedException {
        if (isStopped()) {
            return;
        }
        byte[] body = api.encodeBatch(batch);
        if (body.length > MAX_BATCH_BYTES && batch.size() > 1) {
            deliverHalves(batch);
            return;
        }
        boolean newToken = false;
        long retryMs = FIRST_RETRY_MS;
        while (reserve(batch.size())) {
            Delivery delivery = send(body, batch.size());
            outagePauseMs = delivery != Delivery.UNKNOWN && delivery != Delivery.NOT_FROM_LISTENER ? 0
                    : Math.min(Math.max(outagePauseMs * 2, FIRST_RETRY_MS), MAX_RETRY_MS);
            if (delivery == Delivery.UNAUTHORIZED && !newToken && !isStopped()) {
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
                case NOT_FROM_LISTENER:
                    // Not sent again: if a proxy only changed the status of a stored batch, this would write duplicates.
                    log.error("The answer is not from the PerfStation listener. {} samples are not stored", batch.size());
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

    /** The final report must know each batch that is on its way. After the report, returns false. */
    private synchronized boolean reserve(int samples) {
        if (isStopped()) {
            return false;
        }
        inFlight = samples;
        return true;
    }

    private Delivery send(byte[] body, int samples) {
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
        long retryMs = outagePauseMs;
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
        if (isStopped()) {
            return false;
        }
        if (isFinishing()) {
            TimeUnit.MILLISECONDS.sleep(retryMs);
        } else {
            finishing.await(retryMs, TimeUnit.MILLISECONDS);
        }
        return !isStopped();
    }

    /** Also stops the transfer when the time is over, so that no request starts after the limit. */
    private boolean isStopped() {
        if (isTimeOver()) {
            stopped = true;
        }
        return stopped;
    }

    private boolean isFinishing() {
        return finishing.getCount() == 0;
    }

    private boolean isTimeOver() {
        Long end = deadline;
        return end != null && System.nanoTime() - end > 0
                || isFinishing() && System.nanoTime() - lastProgress > noProgressLimitNanos;
    }
}
