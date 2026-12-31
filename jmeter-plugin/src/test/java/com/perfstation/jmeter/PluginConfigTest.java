package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PluginConfigTest {

    private final Map<String, String> parameters = new HashMap<>();
    private final Map<String, String> variables = new HashMap<>();

    @BeforeEach
    void setRequiredParameters() {
        parameters.put(PluginConfig.URL, " https://perfstation.example.com/ ");
        parameters.put(PluginConfig.PROJECT, "shop");
        parameters.put(PluginConfig.SCENARIO, "checkout");
        parameters.put(PluginConfig.ENVIRONMENT, "staging");
        variables.put(PluginConfig.API_TOKEN_VARIABLE, "at-variable");
    }

    private PluginConfig config() {
        return new PluginConfig(parameters::get, variables::get);
    }

    @Test
    void usesTheDefaults() {
        parameters.put(PluginConfig.NOTE, " ");
        PluginConfig config = config();

        assertEquals("https://perfstation.example.com", config.url);
        assertEquals(config.url, config.listenerUrl);
        assertEquals("at-variable", config.apiToken);
        assertEquals(500, config.batchSize);
        assertNull(config.note);
    }

    @Test
    void prefersTheTokenParameter() {
        parameters.put(PluginConfig.API_TOKEN, "at-parameter");
        assertEquals("at-parameter", config().apiToken);
    }

    @Test
    void sendsDuringTheTestWithoutTheParameter() {
        assertEquals(SendMode.DURING_TEST, config().sendMode);
        parameters.put(PluginConfig.SEND, "after-test");
        assertEquals(SendMode.AFTER_TEST, config().sendMode);
        assertEquals("perfstation", config().cliPath);

        parameters.put(PluginConfig.SEND, "later");
        assertTrue(assertThrows(IllegalArgumentException.class, this::config).getMessage()
                .contains("during-test or after-test"));
    }

    @Test
    void needsTheAddressOnlyDuringTheTest() {
        parameters.remove(PluginConfig.URL);
        assertThrows(IllegalArgumentException.class, this::config);

        parameters.put(PluginConfig.SEND, "after-test");
        assertNull(config().url);
    }

    @Test
    void usesTheTokenOfTheCliOnlyForAnUpload() {
        variables.clear();
        variables.put(PerfStationCli.TOKEN_VARIABLE, "at-cli");
        assertThrows(IllegalArgumentException.class, this::config);

        parameters.put(PluginConfig.SEND, "after-test");
        assertNull(config().apiToken);
    }

    @Test
    void needsAToken() {
        variables.clear();
        assertTrue(assertThrows(IllegalArgumentException.class, this::config).getMessage()
                .contains(PluginConfig.API_TOKEN_VARIABLE));
    }

    @ParameterizedTest
    @ValueSource(strings = {PluginConfig.URL, PluginConfig.PROJECT, PluginConfig.SCENARIO, PluginConfig.ENVIRONMENT})
    void needsTheRequiredParameters(String name) {
        parameters.put(name, "");
        assertTrue(assertThrows(IllegalArgumentException.class, this::config).getMessage().contains(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "501", "-1", "many"})
    void refusesABatchSizeThatTheListenerDoesNotAccept(String size) {
        parameters.put(PluginConfig.BATCH_SIZE, size);
        assertThrows(IllegalArgumentException.class, this::config);
    }

    /** A service of Docker Compose can have a name with an underscore. */
    @ParameterizedTest
    @ValueSource(strings = {"http://perf_station", "http://perf_station:5050", "https://perf_station:5050/tools"})
    void acceptsAnUnderscoreInTheHostName(String url) {
        parameters.put(PluginConfig.URL, url + "/");
        assertEquals(url, config().url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"perfstation.example.com", "ftp://perfstation.example.com", "https://", "https://a b",
        "https://perfstation.example.com/?token=secret", "https://user:secret@perfstation.example.com",
        "https://user:secret@perf_station:5050", "http://perf_station:port", "http://:5050"})
    void refusesAnAddressThatIsNotValid(String url) {
        parameters.put(PluginConfig.URL, url);
        assertFalse(assertThrows(IllegalArgumentException.class, this::config).getMessage().contains("secret"));
    }
}
