package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.apache.jmeter.util.JMeterUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UserSettingsTest {

    @TempDir
    Path directory;
    private Path file;

    @BeforeEach
    void setFile() {
        file = directory.resolve("user.properties");
    }

    private void write(String text) throws IOException {
        Files.write(file, text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private String read() throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
    }

    private void save(String name, String value) throws IOException {
        UserSettings.save(file, Collections.singletonMap(name, value));
    }

    private String load(String name) throws IOException {
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
        }
        return properties.getProperty(name);
    }

    @Test
    void createsTheFile() throws Exception {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("perfstation.url", "https://perfstation.example.com");
        values.put("perfstation.environment", "staging");
        UserSettings.save(file, values);

        assertEquals("https://perfstation.example.com", load("perfstation.url"));
        assertEquals("staging", load("perfstation.environment"));
        assertFalse(read().contains("#"), "The file has a comment with the date");
    }

    @Test
    void changesOnlyItsOwnLine() throws Exception {
        write("# My settings: caf\u00e9\r\nsummariser.interval=10\r\n\r\n perfstation.environment : staging\r\n"
                + "#perfstation.environment=comment\r\nlast=1");
        save("perfstation.environment", "production");

        assertEquals("# My settings: caf\u00e9\r\nsummariser.interval=10\r\n\r\nperfstation.environment=production\r\n"
                + "#perfstation.environment=comment\r\nlast=1", read());
    }

    @Test
    void addsALineAfterAFileWithoutALineEnd() throws Exception {
        write("a=1\nlast=2");
        save("perfstation.environment", "staging");

        assertEquals("2", load("last"));
        assertEquals("staging", load("perfstation.environment"));
    }

    /** A backslash at the end of the last line would make the new line a part of the old value. */
    @ParameterizedTest
    @ValueSource(strings = {"plugin.dir=C:\\\\tools\\", "plugin.dir=C:\\\\tools\\\n", "plugin.dir=C:\\\\tools\\\r\n",
        "a=1\nplugin.dir=C:\\\\\\\n  tools\\"})
    void addsALineAfterAnOpenLine(String old) throws Exception {
        write(old);
        save("perfstation.url", "https://perfstation.example.com");
        save("perfstation.environment", "staging");

        assertEquals("C:\\tools", load("plugin.dir"));
        assertEquals("https://perfstation.example.com", load("perfstation.url"));
        assertEquals("staging", load("perfstation.environment"));
        assertTrue(read().startsWith(old), read());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a=C:\\\\\n", "# C:\\tools\\\n"})
    void addsNoEmptyLineAfterACompleteLine(String old) throws Exception {
        write(old);
        save("perfstation.environment", "staging");

        assertEquals(old + "perfstation.environment=staging" + System.lineSeparator(), read());
    }

    @Test
    void triesAgainToSaveAValue() throws Exception {
        JMeterProperties.reset();
        JMeterUtils.setProperty("user.properties", directory.resolve("missing/user.properties").toString());
        assertThrows(IOException.class,
                () -> UserSettings.save(Collections.singletonMap("perfstation.url", "https://a.example.com")));
        assertEquals("https://a.example.com", JMeterUtils.getProperty("perfstation.url"));

        write("a=1\n");
        JMeterUtils.setProperty("user.properties", file.toString());
        UserSettings.save(Collections.emptyMap());
        assertEquals("https://a.example.com", load("perfstation.url"));
        JMeterProperties.reset();
    }

    @Test
    void changesTheValueThatJMeterUses() throws Exception {
        write("perfstation.environment=first\nperfstation.environment=second\n");
        save("perfstation.environment", "third");

        assertEquals("third", load("perfstation.environment"));
    }

    @Test
    void replacesAValueOnMoreLines() throws Exception {
        write("a=1\nperfstation.environment=stag\\\n  ing\nplugin.path=one,\\\n  perfstation.url=no\n");
        save("perfstation.environment", "production");
        save("perfstation.url", "https://perfstation.example.com");

        assertEquals("production", load("perfstation.environment"));
        assertEquals("https://perfstation.example.com", load("perfstation.url"));
        assertEquals("one,perfstation.url=no", load("plugin.path"));
        assertEquals("1", load("a"));
    }

    @Test
    void doesNotAddAnEmptyValue() throws Exception {
        byte[] old = "a=1\n".getBytes(StandardCharsets.ISO_8859_1);
        Files.write(file, old);
        save("perfstation.api.token", "");

        assertArrayEquals(old, Files.readAllBytes(file));
    }

    @Test
    void removesAnOldValue() throws Exception {
        write("perfstation.api.token=at-secret\n");
        save("perfstation.api.token", "");

        assertEquals("", load("perfstation.api.token"));
        assertFalse(read().contains("at-secret"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"C:\\certs\\new\\ca.pem", "p\u0159edprodukce", "a=b: c#d!", " #x", "\u6e2c\u8a66", "end\\"})
    void keepsSpecialCharacters(String value) throws Exception {
        write("a=1\n");
        save("perfstation.environment", value);
        assertEquals(value, load("perfstation.environment"));
        save("perfstation.environment", value + "2");
        assertEquals(value + "2", load("perfstation.environment"));
        assertEquals("1", load("a"));
    }
}
