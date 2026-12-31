package com.perfstation.jmeter;

import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.jmeter.samplers.SampleResult;

/** Converts a JMeter result to a PerfStation sample. */
final class SampleMapper {

    static final int MAX_TEXT_LENGTH = 4096;

    private static final long MAX_TIMESTAMP = 8_640_000_000_000_000L;
    /** The listener refuses a label that has only these characters. They are the white space of JavaScript. */
    private static final Pattern BLANK = Pattern.compile(
            "[\\t-\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]*");
    /**
     * In a distributed test, JMeter starts each thread name with the address of the remote engine, as the user wrote
     * it. A host name without a port looks the same as a part of the thread group name, so it is not recognized.
     */
    private static final Pattern REMOTE_ENGINE = Pattern.compile(
            "^(\\d+(?:\\.\\d+){3}(?::\\d+)?|\\[[^\\]\\s]+](?::\\d+)?|[^\\s:]+:\\d+)-");

    private final String localHostname;

    /** @param localHostname the host that runs the threads, or null in a distributed test */
    SampleMapper(String localHostname) {
        this.localHostname = localHostname;
    }

    /** Returns null when the listener would reject the sample, and the full batch with it. */
    Sample map(SampleResult result) {
        Sample sample = new Sample();
        sample.timestamp = result.getTimeStamp();
        sample.elapsed = result.getTime();
        sample.label = text(result.getSampleLabel());
        sample.success = result.isSuccessful();
        sample.allThreads = result.getAllThreads();
        if (sample.label == null || sample.timestamp < 0 || sample.timestamp > MAX_TIMESTAMP
                || count(sample.elapsed) == null || sample.allThreads < 0) {
            return null;
        }
        sample.responseCode = text(result.getResponseCode());
        sample.responseMessage = shortText(result.getResponseMessage());
        sample.bytes = count(result.getBytesAsLong());
        sample.sentBytes = count(result.getSentBytes());
        sample.grpThreads = result.getGroupThreads() < 0 ? null : result.getGroupThreads();
        sample.latency = count(result.getLatency());
        sample.connect = count(result.getConnectTime());
        sample.threadName = text(result.getThreadName());
        sample.hostname = localHostname == null ? remoteEngine(sample.threadName) : localHostname;
        URL url = result.getURL();
        sample.sutHostname = url == null ? null : text(url.getHost());
        sample.failureMessage = shortText(result.getFirstAssertionFailureMessage());
        sample.dataType = text(result.getDataType());
        sample.idleTime = count(result.getIdleTime());
        return sample;
    }

    private static String remoteEngine(String threadName) {
        Matcher matcher = REMOTE_ENGINE.matcher(threadName == null ? "" : threadName);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** PerfStation stores these values as 32-bit integers. A value that does not fit is unknown, not zero. */
    private static Long count(long value) {
        return value < 0 || value > Integer.MAX_VALUE ? null : value;
    }

    /** PostgreSQL cannot store the NUL character. */
    private static String text(String value) {
        if (value == null) {
            return null;
        }
        String stored = value.indexOf('\0') < 0 ? value : value.replace("\0", "");
        return BLANK.matcher(stored).matches() ? null : stored;
    }

    private static String shortText(String value) {
        String stored = text(value);
        if (stored == null || stored.length() <= MAX_TEXT_LENGTH) {
            return stored;
        }
        // An emoji has two characters. Do not keep only the first one.
        boolean dividesPair = Character.isHighSurrogate(stored.charAt(MAX_TEXT_LENGTH - 1));
        return stored.substring(0, dividesPair ? MAX_TEXT_LENGTH - 1 : MAX_TEXT_LENGTH);
    }
}
