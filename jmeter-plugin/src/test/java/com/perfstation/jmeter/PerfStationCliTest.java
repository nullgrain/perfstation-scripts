package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    private PerfStationCli cliWithoutAddress() {
        return new PerfStationCli(FakePerfStation.config("", PluginConfig.CLI_PATH, script.path.toString(),
                PluginConfig.SEND, "after-test"));
    }

    /** The address is also the start of the link to the test run. */
    @Test
    void usesTheSavedAddressWithoutASlashAtTheEnd() throws Exception {
        script.saveUrl(" https://saved.example.com/perf// ");
        PerfStationCli cli = cliWithoutAddress();
        cli.check();

        assertEquals("https://saved.example.com/perf", cli.url());
        assertTrue(script.check().contains("--base-url=https://saved.example.com/perf "), script.check());
    }

    @Test
    void refusesAWrongSavedAddress() throws Exception {
        for (String missing : new String[] {null, "", " "}) {
            script.saveUrl(missing);
            String message = assertThrows(IOException.class, () -> cliWithoutAddress().check()).getMessage();
            assertTrue(message.startsWith("The PerfStation CLI has no server address."), message);
        }
        for (String wrong : new String[] {"perfstation", "https://name:secret@saved.example.com"}) {
            script.saveUrl(wrong);
            String message = assertThrows(IllegalArgumentException.class, () -> cliWithoutAddress().check()).getMessage();
            assertTrue(message.startsWith("The server address of the PerfStation CLI must"), message);
            assertFalse(message.contains("secret"), message);
        }
    }

    @Test
    void doesNotStartTheCliAtTheEndOfTheJvm() {
        PerfStationCli cli = cli();
        cli.stop();

        assertEquals("JMeter stops now, so the plugin did not start the PerfStation CLI.",
                assertThrows(IOException.class, () -> cli.upload(results, null)).getMessage());
        assertFalse(script.uploaded());
    }

    @Test
    void uploadsTheFile() throws Exception {
        Path certificate = certificate();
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

        script.answer("echo 'Warning: remote HTTP sends the token without TLS.' >&2; "
                + "echo '{\"error\":{\"code\":\"unauthorized\",\"message\":\"Check the variable.\"}}' >&2; exit 1");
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

    /** For example a results file: the memory is possibly not sufficient for it. */
    @Test
    void doesNotReadALargeFileAsACertificate() throws Exception {
        Path large = directory.resolve("large.pem");
        try (RandomAccessFile file = new RandomAccessFile(large.toFile(), "rw")) {
            file.setLength(5_000_000_000L); // Only the length: the file needs no space on the disk.
        }
        assertEquals("The file " + large + " is too large for a CA certificate", assertThrows(IOException.class,
                () -> cli(PluginConfig.CA_CERT, large.toString()).check()).getMessage());
    }

    private static Path certificate() throws Exception {
        return Paths.get(PerfStationCliTest.class.getResource("/ca.pem").toURI());
    }

    /** The CLI reads the certificate only for the upload, so it finds the problem after the test. */
    @Test
    void refusesAFileWithoutACertificate() throws Exception {
        String block = "-----BEGIN CERTIFICATE-----\nbm90IGEgY2VydGlmaWNhdGU=\n-----END CERTIFICATE-----\n";
        for (String[] wrong : new String[][] {{"", "has no CA certificate in the PEM format"},
            {"127.0.0.1 localhost\n", "has no CA certificate in the PEM format"},
            {block, "has a CA certificate that is not valid"}}) {
            Path file = Files.write(directory.resolve("wrong.pem"), wrong[0].getBytes("UTF-8"));
            assertEquals("The file " + file + " " + wrong[1], assertThrows(IOException.class,
                    () -> cli(PluginConfig.CA_CERT, file.toString()).check()).getMessage());
        }
    }

    /** The CLI also accepts such a file. Java 11 itself refuses the spaces. */
    @Test
    void acceptsACertificateWithOtherTextAndSpaces() throws Exception {
        String text = "Žluťoučký kůň\n-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n"
                + new String(Files.readAllBytes(certificate()), "UTF-8").replace("\n", "  \r\n");
        Path file = Files.write(directory.resolve("all.pem"), text.getBytes("UTF-8"));
        cli(PluginConfig.CA_CERT, file.toString()).check();
        assertTrue(script.check().contains("--cacert=" + file), script.check());
    }

    /** The CLI must run as in the terminal of the user. The Node.js next to the CLI is only for a PATH without one. */
    @Test
    void usesTheNodeOfTheUserBeforeTheOneNextToTheCli() throws Exception {
        script.answer("printf '{\"itemId\":\"%s\"}' \"$PATH\"");
        String path = cli().upload(results, null);
        assertEquals(System.getenv("PATH") + File.pathSeparator + directory, path);
    }

    /** An empty entry in PATH is the current directory. */
    @Test
    void addsNoEmptyEntryToPath() {
        Map<String, String> environment = new HashMap<>(Collections.singletonMap("PATH", ""));
        cli().setEnvironment(environment);
        assertEquals(directory.toString(), environment.get("PATH"));
    }

    @Test
    void explainsAnErrorOfNode() throws Exception {
        script.answerDryRun("cat >&2 << 'END'\nfile:///cli/http-client.js:1\nimport { openAsBlob } from \"node:fs\";\n"
                + "         ^^^^^^^^^^\nSyntaxError: The module does not provide openAsBlob\n    at ModuleJob.run (node:1:2)\n"
                + "\nNode.js v18.17.1\nEND\nexit 1");
        assertEquals("The PerfStation CLI failed with exit code 1. Node.js v18.17.1 stopped with an error. Possibly the "
                + "CLI needs a different version of Node.js. SyntaxError: The module does not provide openAsBlob",
                assertThrows(IOException.class, () -> cli().check()).getMessage());
    }

    @Test
    void explainsAStoppedCheck() throws Exception {
        script.answerDryRun("exit 130");
        assertEquals("Somebody stopped JMeter during the check of the settings.",
                assertThrows(IOException.class, () -> cli().check()).getMessage());
    }

    @Test
    void quotesTheValuesOfTheCommand() {
        assertEquals("--project=shop", PerfStationCli.quote("--project=shop", false));
        assertEquals("'--environment=eu\\west'", PerfStationCli.quote("--environment=eu\\west", false));
        assertEquals("'it'\\''s'", PerfStationCli.quote("it's", false));

        assertEquals("--file=C:\\Temp\\a.csv", PerfStationCli.quote("--file=C:\\Temp\\a.csv", true));
        assertEquals("\"--scenario=check out\"", PerfStationCli.quote("--scenario=check out", true));
        assertEquals("\"say \\\"yes\\\"\"", PerfStationCli.quote("say \"yes\"", true));
        assertEquals("\"--note=in C:\\my results\\\\\"", PerfStationCli.quote("--note=in C:\\my results\\", true));
        assertEquals("\"a \\\\\\\"b\"", PerfStationCli.quote("a \\\"b", true));
    }

    /** A terminal sends Ctrl+C also to the CLI, so the CLI can end before JMeter. */
    @Test
    void explainsAStoppedUpload() throws Exception {
        // A build in the background can ignore the signal of Ctrl+C, so the script uses the exit code.
        for (String end : new String[] {"exit 130", "kill -TERM $$; sleep 5"}) {
            script.answer(end);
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
