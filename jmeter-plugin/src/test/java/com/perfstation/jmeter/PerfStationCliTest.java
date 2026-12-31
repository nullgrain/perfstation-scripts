package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@DisabledOnOs(value = OS.WINDOWS, disabledReason = "The fake CLI is a shell script")
class PerfStationCliTest {

    @TempDir
    Path directory;
    private FakeCli script;
    private Path results;

    @BeforeEach
    void start() throws IOException {
        script = new FakeCli(directory);
        results = Files.write(directory.resolve("results.csv"), "timeStamp".getBytes("UTF-8"));
    }

    private PerfStationCli cli(String... more) {
        String[] all = new String[more.length + 2];
        all[0] = PluginConfig.CLI_PATH;
        all[1] = script.path.toString();
        System.arraycopy(more, 0, all, 2, more.length);
        return new PerfStationCli(FakePerfStation.config("https://perfstation.example.com", all));
    }

    @Test
    void uploadsTheFile() throws Exception {
        Path certificate = Files.createFile(directory.resolve("ca.pem"));
        PerfStationCli cli = cli(PluginConfig.CA_CERT, certificate.toString(), PluginConfig.SUT_VERSION, "1.2.3");
        cli.check();
        assertFalse(script.uploaded());

        assertEquals(FakeCli.ITEM_ID, cli.upload(results, "nightly, all"));

        List<String> arguments = script.arguments();
        for (String argument : new String[] {"--json", "publish", "--base-url=https://perfstation.example.com",
            "--cacert=" + certificate, "--file=" + results, "--project=shop", "--scenario=check out/1",
            "--environment=staging", "--load-generator=jmeter", "--note=nightly, all", "--sut-version=1.2.3"}) {
            assertTrue(arguments.contains(argument), argument + " is not in " + arguments);
        }
    }

    @Test
    void givesTheTokenOnlyInTheEnvironment() throws Exception {
        PerfStationCli cli = cli();
        cli.upload(results, null);

        assertEquals(FakePerfStation.API_TOKEN, script.token());
        assertFalse(script.arguments().toString().contains(FakePerfStation.API_TOKEN));
        assertFalse(cli.describe(results, null).contains(FakePerfStation.API_TOKEN));
    }

    /** With the same identity, PerfStation does not create a second test run. */
    @Test
    void repeatsAnUploadWithTheSameIdentity() throws Exception {
        PerfStationCli cli = cli();
        cli.upload(results, null);
        String first = identity(script.arguments().toString());
        cli.upload(results, null);

        assertEquals(first, identity(script.arguments().toString()));
        assertEquals(first, identity(cli.describe(results, null)));
    }

    private static String identity(String command) {
        return command.replaceAll(".*--source-run-id=([-0-9a-f]+).*", "$1");
    }

    @Test
    void showsTheMessageOfTheCli() throws Exception {
        script.answer("printf '{\"error\":{\"code\":\"not_found\",\"message\":\"No such scenario.\"}}' >&2; exit 1");
        assertEquals("The PerfStation CLI failed with exit code 1. No such scenario.",
                assertThrows(IOException.class, () -> cli().upload(results, null)).getMessage());

        script.answer("printf '{\"error\":{\"code\":\"unauthorized\",\"message\":\"Check the variable.\"}}' >&2; exit 1");
        assertEquals("The PerfStation CLI failed with exit code 1. PerfStation did not accept the API token.",
                assertThrows(IOException.class, () -> cli().upload(results, null)).getMessage());

        script.answer("echo 'env: node: No such file' >&2; exit 127");
        assertEquals("The PerfStation CLI failed with exit code 127. env: node: No such file",
                assertThrows(IOException.class, () -> cli().upload(results, null)).getMessage());
    }

    @Test
    void refusesAnAnswerWithoutATestRun() throws Exception {
        for (String answer : new String[] {"true", "echo text", "echo '{}'", "echo '{\"itemId\":null}'"}) {
            script.answer(answer);
            assertThrows(IOException.class, () -> cli().upload(results, null), answer);
        }
    }

    @Test
    void reportsAMissingCli() throws Exception {
        Files.delete(script.path);
        String message = assertThrows(IOException.class, () -> cli().check()).getMessage();
        assertTrue(message.startsWith("The plugin cannot start the PerfStation CLI " + script.path), message);
    }

    @Test
    void examinesTheValuesBeforeTheTest() throws Exception {
        PerfStationCli cli = cli(PluginConfig.NOTE, "nightly", PluginConfig.SUT_VERSION, "1.2.3");
        cli.check();
        for (String argument : new String[] {"--note=nightly", "--sut-version=1.2.3", "--environment=staging"}) {
            assertTrue(script.check().contains(argument), script.check());
        }
        Path example = Paths.get(script.check().replaceAll(".*--file=(\\S+).*", "$1"));
        assertFalse(Files.exists(example), "The file of the check stays");

        script.answerDryRun("printf '{\"error\":{\"code\":\"invalid_option\",\"message\":\"Too long.\"}}' >&2; exit 1");
        assertEquals("The PerfStation CLI failed with exit code 1. Too long.",
                assertThrows(IOException.class, cli::check).getMessage());
        assertFalse(script.uploaded());
    }

    @Test
    void needsAnExistingCertificate() {
        Path missing = directory.resolve("missing.pem");
        assertEquals("The plugin cannot read the CA certificate " + missing, assertThrows(IOException.class,
                () -> cli(PluginConfig.CA_CERT, missing.toString()).check()).getMessage());
    }

    @Test
    void quotesTheValuesOfTheCommand() {
        assertEquals("--project=shop", PerfStationCli.quote("--project=shop", false));
        assertEquals("'--environment=eu\\west'", PerfStationCli.quote("--environment=eu\\west", false));
        assertEquals("'it'\\''s'", PerfStationCli.quote("it's", false));

        assertEquals("--file=C:\\Temp\\a.csv", PerfStationCli.quote("--file=C:\\Temp\\a.csv", true));
        assertEquals("\"--scenario=check out\"", PerfStationCli.quote("--scenario=check out", true));
        assertEquals("\"say \\\"yes\\\"\"", PerfStationCli.quote("say \"yes\"", true));
    }

    /** A terminal sends Ctrl+C also to the CLI, so the CLI can end before JMeter. */
    @Test
    void explainsAStoppedUpload() throws Exception {
        for (String signal : new String[] {"INT", "TERM"}) {
            script.answer("kill -" + signal + " $$; sleep 5");
            String message = assertThrows(IOException.class, () -> cli().upload(results, null)).getMessage();
            assertTrue(message.startsWith("Somebody stopped the upload. PerfStation possibly has the test run"), message);
        }
    }

    /** The user runs the command after a failed upload, so it must not have less time than the plugin. */
    @Test
    void givesTheCommandTheSameTimeAsTheUpload() throws Exception {
        PerfStationCli cli = cli();
        cli.upload(results, null);

        assertTrue(script.arguments().contains("--timeout=300000"), script.arguments().toString());
        assertTrue(cli.describe(results, null).contains(" --timeout=300000 "), cli.describe(results, null));
    }

    /** On Windows, a program can still use the file. A directory with a file gives the same error on each system. */
    @Test
    void continuesWhenAFileStays() throws Exception {
        PerfStationCli.delete(directory);
        assertTrue(Files.exists(results));
    }

    @Test
    void describesACommandForAShell() {
        String command = cli().describe(directory.resolve("it's.csv"), null);
        assertTrue(command.contains("'--scenario=check out/1'"), command);
        assertTrue(command.contains("it'\\''s.csv'"), command);
        assertTrue(command.contains(" --project=shop "), command);
    }
}
