package com.perfstation.jmeter;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;

/** The samples of a test in a file with the CSV format of JMeter. The columns do not depend on the JMeter settings. */
final class ResultsFile implements Closeable {

    /** PerfStation needs the thread name, the data type, the URL and the idle time to recognize transactions. */
    private static final String HEADER = "timeStamp,elapsed,label,responseCode,responseMessage,threadName,dataType,"
            + "success,failureMessage,bytes,sentBytes,grpThreads,allThreads,URL,Latency,IdleTime,Connect,Hostname";

    final Path path;
    private final BufferedWriter writer;
    private long samples;
    private boolean closed;

    ResultsFile() throws IOException {
        path = createTemporaryFile("perfstation-", ".csv");
        // Files.newBufferedWriter refuses a text with one half of a surrogate pair. This writer replaces the character.
        writer = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(path), StandardCharsets.UTF_8));
        writer.write(HEADER);
        writer.write('\n');
    }

    /** For a directory that does not exist, the error of Java has only the path of the file. */
    static Path createTemporaryFile(String start, String end) throws IOException {
        String directory = System.getProperty("java.io.tmpdir");
        try {
            return Files.createTempFile(Paths.get(directory), start, end);
        } catch (IOException | InvalidPathException e) {
            throw new IOException("The plugin cannot create a file in the directory for temporary files " + directory
                    + ". Make sure that the directory exists, that it has free space, and that JMeter can write to it.", e);
        }
    }

    /** After {@link #close}, a sample has no effect: a test that somebody stopped can still create some. */
    synchronized void write(Sample sample) throws IOException {
        if (closed) {
            return;
        }
        // From the URL, the plugin sends only the host name.
        String url = sample.sutHostname == null ? null : "http://" + sample.sutHostname;
        Object[] values = {sample.timestamp, sample.elapsed, sample.label, sample.responseCode, sample.responseMessage,
            sample.threadName, sample.dataType, sample.success, sample.failureMessage, sample.bytes, sample.sentBytes,
            sample.grpThreads, sample.allThreads, url, sample.latency, sample.idleTime, sample.connect,
            sample.hostname};
        StringBuilder line = new StringBuilder();
        for (Object value : values) {
            line.append(line.length() == 0 ? "" : ",").append(value == null ? "" : quote(value.toString()));
        }
        writer.append(line).append('\n');
        samples++;
    }

    private static String quote(String value) {
        boolean special = value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        return special ? '"' + value.replace("\"", "\"\"") + '"' : value;
    }

    synchronized long samples() {
        return samples;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        writer.close();
    }
}
