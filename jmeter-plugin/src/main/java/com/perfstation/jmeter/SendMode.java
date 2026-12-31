package com.perfstation.jmeter;

/** When the plugin sends the results of a test. One test has only one mode, so it never has two test runs. */
enum SendMode {
    OFF("", "Do not send"),
    DURING_TEST("during-test", "During the test"),
    AFTER_TEST("after-test", "After the test, with the PerfStation CLI"),
    /** Only in the settings window: JMeter knows the result of an expression only during the test. */
    IN_LISTENER(null, "As in the PerfStation listener");

    /** The value of the listener parameter. A disabled listener is {@link #OFF}. */
    final String value;
    private final String title;

    SendMode(String value, String title) {
        this.value = value;
        this.title = title;
    }

    /** A listener from an older version of the plugin does not have the parameter. */
    static SendMode of(String value) {
        if (value == null || value.isEmpty() || value.equals(DURING_TEST.value)) {
            return DURING_TEST;
        }
        if (value.equals(AFTER_TEST.value)) {
            return AFTER_TEST;
        }
        throw new IllegalArgumentException("The parameter " + PluginConfig.SEND + " must be " + DURING_TEST.value
                + " or " + AFTER_TEST.value);
    }

    @Override
    public String toString() {
        return title;
    }
}
