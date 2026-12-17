package com.perfstation.jmeter;

/**
 * One sample in the JSON format of {@code POST /api/v1/test-run/log-samples}. The field names are the API names.
 * A null field is unknown and is not in the JSON.
 */
final class Sample {
    long timestamp;
    long elapsed;
    String label;
    boolean success;
    int allThreads;
    String responseCode;
    String responseMessage;
    Long bytes;
    Long sentBytes;
    Integer grpThreads;
    Long latency;
    Long connect;
    String hostname;
    String sutHostname;
    String threadName;
    String failureMessage;
}
