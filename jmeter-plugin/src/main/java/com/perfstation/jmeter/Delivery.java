package com.perfstation.jmeter;

/** The result of one request that sends a batch. */
enum Delivery {
    /** The listener confirmed that it stored the batch. */
    STORED,
    /** The batch did not reach the listener. It is safe to send it again. */
    NOT_SENT,
    /** The listener did not accept the ingestion token. It did not store the batch. */
    UNAUTHORIZED,
    /** The request was too large. The listener did not store the batch. */
    TOO_LARGE,
    /** The test run does not accept samples any more. The listener did not store the batch. */
    RUN_CLOSED,
    /** The listener did not accept the batch. */
    REJECTED,
    /** The request was sent, but there is no clear answer. The listener possibly stored the batch. */
    UNKNOWN
}
