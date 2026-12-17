package com.perfstation.jmeter;

/** What the plugin knows about the samples of a test run. */
final class DeliveryReport {
    final long received;
    final long stored;
    /** Possibly stored: the listener did not give a clear answer. */
    final long unknown;

    DeliveryReport(long received, long stored, long unknown) {
        this.received = received;
        this.stored = stored;
        this.unknown = unknown;
    }

    long notStored() {
        return received - stored - unknown;
    }

    boolean isComplete() {
        return stored == received;
    }

    @Override
    public String toString() {
        return received + " samples: " + stored + " stored, " + notStored() + " not stored, " + unknown + " unknown";
    }
}
