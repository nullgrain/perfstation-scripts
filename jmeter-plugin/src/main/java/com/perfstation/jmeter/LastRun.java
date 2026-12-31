package com.perfstation.jmeter;

import java.util.Properties;
import org.apache.jmeter.util.JMeterUtils;

/**
 * The last test run that this JMeter process ended in PerfStation. Other plugins can read these JMeter properties, for
 * example to show the result. The properties are not in a file.
 *
 * <p>A test without the PerfStation listener does not change them. A reader compares {@link #TEST_START} with the JMeter
 * property {@code TESTSTART.MS}: the values are equal only when the run is from the last test.
 */
final class LastRun {

    static final String ID = "perfstation.last.run.id";
    static final String PROJECT = "perfstation.last.run.project";
    static final String SCENARIO = "perfstation.last.run.scenario";
    static final String SERVER_URL = "perfstation.last.run.server.url";
    static final String TEST_START = "perfstation.last.run.test.start";
    /** JMeter sets this property at the start of each test. */
    static final String JMETER_TEST_START = "TESTSTART.MS";

    private LastRun() {
    }

    /** @param serverUrl the address that the run went to. The property {@code perfstation.url} can be different. */
    static void save(String id, PluginConfig config, String serverUrl) {
        Properties properties = JMeterUtils.getJMeterProperties();
        if (properties == null) {
            return;
        }
        properties.setProperty(PROJECT, config.project);
        properties.setProperty(SCENARIO, config.scenario);
        properties.setProperty(SERVER_URL, serverUrl);
        String testStart = properties.getProperty(JMETER_TEST_START);
        if (testStart != null) {
            properties.setProperty(TEST_START, testStart);
        }
        properties.setProperty(ID, id);
    }

    /** A new test starts. Without this, a reader takes the run of the test before it. */
    static void clear() {
        Properties properties = JMeterUtils.getJMeterProperties();
        if (properties != null) {
            for (String name : new String[] {ID, PROJECT, SCENARIO, SERVER_URL, TEST_START}) {
                properties.remove(name);
            }
        }
    }
}
