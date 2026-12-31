package com.perfstation.jmeter;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Writes the samples to a file during the test, and uploads the file after the test. */
final class UploadAfterTest {

    private static final Logger log = LoggerFactory.getLogger(UploadAfterTest.class);

    /** The message for the user, and if it is a problem. */
    static final class Outcome {
        final String message;
        final boolean problem;

        private Outcome(String message, boolean problem) {
            this.message = message;
            this.problem = problem;
        }
    }

    private final PluginConfig config;
    private final PerfStationCli cli;
    private final ResultsFile results;
    /** These values do not change after {@link #close}, so the methods that read them after it need no lock. */
    private long missing;
    private IOException writeError;
    private boolean closed;

    UploadAfterTest(PluginConfig config, PerfStationCli cli) throws IOException {
        this.config = config;
        this.cli = cli;
        cli.check();
        results = new ResultsFile();
        log.info("The plugin writes the samples to {}", results.path);
    }

    /** @param sample null for a sample that PerfStation cannot store */
    synchronized void add(Sample sample) {
        if (closed) {
            // A test that somebody stopped can still create samples. They are not missing.
            return;
        }
        if (sample == null || writeError != null) {
            missing++;
            return;
        }
        try {
            results.write(sample);
        } catch (IOException e) {
            log.error("The plugin cannot write to {}", results.path, e);
            writeError = e;
            missing++;
        }
    }

    /** Uploads the file and deletes it. The file stays when there is a problem. */
    Outcome upload() {
        if (!close()) {
            return incompleteFile();
        }
        if (results.samples() == 0) {
            return noSamples();
        }
        System.out.println("PerfStation: the upload of " + results.samples() + " samples starts.");
        try {
            String id = cli.upload(results.path, note());
            LastRun.save(id, config.project, config.scenario);
            PerfStationCli.delete(results.path);
            return new Outcome((missing > 0 ? "THE SAMPLES ARE NOT COMPLETE. " : "") + results.samples()
                    + " samples uploaded, " + missing + " not uploaded. " + PerfStationApi.runUrl(cli.url(), config, id),
                    missing > 0);
        } catch (IOException e) {
            log.error("The plugin cannot upload the results", e);
            return new Outcome("The upload failed. " + e.getMessage() + " " + uploadLater(), true);
        }
    }

    /** Ends an upload that takes too long at the end of the JVM. The method {@link #upload} then keeps the file. */
    void stop() {
        cli.stop();
    }

    /** At the end of the JVM, there is no time for an upload. */
    Outcome keepFile() {
        if (!close()) {
            return incompleteFile();
        }
        return results.samples() == 0 ? noSamples() : new Outcome(
                "The plugin did not upload the results, because JMeter stops now. " + uploadLater(), true);
    }

    private Outcome noSamples() {
        PerfStationCli.delete(results.path);
        return new Outcome("The test has no samples, so the plugin did not upload a test run.", true);
    }

    private Outcome incompleteFile() {
        return new Outcome("The plugin did not upload the results, because it could not write all samples to the file "
                + results.path + ". " + writeError.getMessage(), true);
    }

    private String uploadLater() {
        return "The results are in the file " + results.path + ". To upload them, set the environment variable "
                + PerfStationCli.TOKEN_VARIABLE + " and use this command: " + cli.describe(results.path, note());
    }

    private String note() {
        String text = "JMeter plugin: " + missing + " samples are missing";
        String note = config.note == null ? text : config.note + " | " + text;
        return missing == 0 || note.length() > PerfStationApi.MAX_NOTE_LENGTH ? config.note : note;
    }

    private synchronized boolean close() {
        closed = true;
        try {
            results.close();
        } catch (IOException e) {
            log.error("The plugin cannot write to {}", results.path, e);
            writeError = writeError == null ? e : writeError;
        }
        return writeError == null;
    }
}
