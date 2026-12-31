package com.perfstation.jmeter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.jmeter.util.JMeterUtils;

/** JMeter has its properties in a static field, so each test starts with new ones. */
final class JMeterProperties {

    private JMeterProperties() {
    }

    static void reset() throws IOException {
        Path empty = Files.createTempFile("jmeter", ".properties");
        try {
            JMeterUtils.loadJMeterProperties(empty.toString());
        } finally {
            Files.delete(empty);
        }
    }
}
