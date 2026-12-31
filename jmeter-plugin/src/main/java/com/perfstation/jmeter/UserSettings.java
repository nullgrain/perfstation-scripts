package com.perfstation.jmeter;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.jmeter.util.JMeterUtils;

/** Saves settings in the file {@code user.properties}. JMeter reads this file at each start, also without a window. */
final class UserSettings {

    /** These values are for the server with the address {@code perfstation.url} on this computer. */
    private static final List<String> SERVER_SETTINGS = Arrays.asList(PluginConfig.LISTENER_URL,
            PluginConfig.API_TOKEN, PluginConfig.CA_CERT);
    private static final String FILE = "user.properties";
    private static final Pattern LINE = Pattern.compile("([^\\r\\n]*)(\\r\\n|\\r|\\n|$)");

    /** The values that are not in the file because of an error. The next call tries again. */
    private static final Map<String, String> NOT_SAVED = new LinkedHashMap<>();

    private UserSettings() {
    }

    /**
     * Returns false for a value that is possibly for a different server. A token must not go to a different server.
     *
     * @param address the address in the test plan, or an empty text
     */
    static boolean isForServer(String name, String address) {
        return !SERVER_SETTINGS.contains(name) || address.isEmpty()
                || withoutSlash(address).equals(withoutSlash(JMeterUtils.getPropDefault(PluginConfig.URL, "")));
    }

    private static String withoutSlash(String address) {
        return address.trim().replaceAll("/+$", "");
    }

    /** The values are immediately valid, also when the file cannot be changed. */
    static void save(Map<String, String> values) throws IOException {
        values.forEach(JMeterUtils::setProperty);
        NOT_SAVED.putAll(values);
        save(file(), NOT_SAVED);
        NOT_SAVED.clear();
    }

    static Path file() {
        String name = JMeterUtils.getPropDefault(FILE, FILE);
        File found = JMeterUtils.findFile(name);
        return found.exists() ? found.toPath() : new File(JMeterUtils.getJMeterBinDir(), name).toPath();
    }

    /** Changes only the lines of these settings. All other lines and comments stay the same. */
    static void save(Path file, Map<String, String> values) throws IOException {
        // One byte is one character in this encoding, so all other bytes of the file stay the same.
        String old = Files.exists(file) ? new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1) : "";
        String text = old;
        for (Map.Entry<String, String> value : values.entrySet()) {
            text = replace(text, value.getKey(), value.getValue());
        }
        if (!text.equals(old)) {
            Files.write(file, text.getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    private static String replace(String text, String name, String value) throws IOException {
        String lineEnd = text.contains("\r\n") ? "\r\n" : System.lineSeparator();
        List<String> entries = entries(text);
        int last = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (parse(entries.get(i)).containsKey(name)) {
                last = i;
            }
        }
        if (last >= 0 ? value.equals(parse(entries.get(last)).getProperty(name)) : value.isEmpty()) {
            return text;
        }
        String entry = format(name, value) + lineEnd;
        if (last >= 0) {
            // JMeter uses the last value of a property.
            entries.set(last, entry);
        } else {
            if (!text.isEmpty() && !text.endsWith("\n") && !text.endsWith("\r")) {
                entries.add(lineEnd);
            }
            if (isOpen(text)) {
                // An empty line ends a property that continues on the next line.
                entries.add(lineEnd);
            }
            entries.add(entry);
        }
        return String.join("", entries);
    }

    /** An entry is a comment, an empty line, or a property. A property continues after a backslash at the line end. */
    private static List<String> entries(String text) {
        List<String> entries = new ArrayList<>();
        StringBuilder entry = new StringBuilder();
        Matcher line = LINE.matcher(text);
        while (line.find() && !line.group().isEmpty()) {
            boolean comment = entry.length() == 0 && line.group(1).trim().matches("[#!].*");
            entry.append(line.group());
            if (comment || !continues(line.group(1))) {
                entries.add(entry.toString());
                entry.setLength(0);
            }
        }
        if (entry.length() > 0) {
            entries.add(entry.toString());
        }
        return entries;
    }

    /** The last line has a backslash at its end, so the next line would be a part of the same property. */
    private static boolean isOpen(String text) {
        List<String> entries = entries(text);
        String last = entries.isEmpty() ? "" : entries.get(entries.size() - 1);
        boolean comment = last.trim().matches("(?s)[#!].*");
        return !comment && continues(last.replaceFirst("(\r\n|\r|\n)$", ""));
    }

    private static boolean continues(String line) {
        int backslashes = 0;
        while (backslashes < line.length() && line.charAt(line.length() - 1 - backslashes) == '\\') {
            backslashes++;
        }
        return backslashes % 2 == 1;
    }

    private static Properties parse(String entry) throws IOException {
        Properties properties = new Properties();
        try {
            properties.load(new StringReader(entry));
        } catch (IllegalArgumentException e) {
            // A wrong \\u sequence. JMeter cannot read such a file, but this is not a problem of this entry.
            properties.clear();
        }
        return properties;
    }

    private static String format(String name, String value) throws IOException {
        Properties property = new Properties();
        property.setProperty(name, value);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        property.store(output, null);
        // The first line is a comment with the date.
        String[] lines = output.toString("ISO-8859-1").trim().split("\\R");
        return lines[lines.length - 1];
    }
}
