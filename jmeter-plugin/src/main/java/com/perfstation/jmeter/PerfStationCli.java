package com.perfstation.jmeter;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Uploads a file with results. The CLI reads the token only from its environment, so it is not in the command. */
class PerfStationCli {

    static final String TOKEN_VARIABLE = "PERFSTATION_CLI_API_TOKEN";
    private static final int CHECK_LIMIT_SECONDS = 30;
    /** After this time, the plugin does not wait for the end of the CLI, but kills it. */
    private static final int STOP_LIMIT_SECONDS = 1;
    /** The longest time that the CLI accepts for one request. */
    private static final int REQUEST_LIMIT_MS = 300_000;
    private static final int UPLOAD_LIMIT_SECONDS = 420;
    private static final int MAX_MESSAGE = 500;
    /** Much larger than a file with all public CA certificates. */
    private static final long MAX_CERTIFICATE_BYTES = 10_000_000;

    /** The exit codes after Ctrl+C and after a stop signal. A terminal sends Ctrl+C to JMeter and also to the CLI. */
    private static final List<Integer> STOP_CODES = Arrays.asList(130, 143);
    private static final Pattern CERTIFICATE =
            Pattern.compile("-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", Pattern.DOTALL);
    /** When Node.js cannot run a program, it writes the code, the error, the stack trace and its version. */
    private static final Pattern NODE_ERROR =
            Pattern.compile("^(\\w*Error\\b[^\\r\\n]*).*^(Node\\.js v[\\d.]+)", Pattern.DOTALL | Pattern.MULTILINE);
    private static final Logger log = LoggerFactory.getLogger(PerfStationCli.class);

    private static final class FailedException extends IOException {
        private static final long serialVersionUID = 1L;
        final int exitCode;

        FailedException(int exitCode, String message) {
            super("The PerfStation CLI failed with exit code " + exitCode + ". " + message);
            this.exitCode = exitCode;
        }
    }

    private final PluginConfig config;
    /** The identity makes the upload repeatable: PerfStation does not create a second test run for the same one. */
    private final String sourceRunId = UUID.randomUUID().toString();
    private String url;
    private volatile Process process;
    private volatile boolean stopped;

    PerfStationCli(PluginConfig config) {
        this.config = config;
        url = config.url;
    }

    /**
     * Finds a wrong setting before the test, not after it. The CLI examines the values with its own rules. It does not
     * connect to PerfStation, so a wrong token or a missing scenario is still possible.
     */
    void check() throws IOException {
        if (url == null) {
            url = savedUrl();
        }
        // The CLI reads this file only for an upload.
        if (config.caCert != null) {
            checkCertificate(config.caCert);
        }
        Path example = fileWithOneSample();
        try {
            List<String> command = command(example, config.note);
            command.add(1, "--json");
            command.add("--dry-run");
            runCheck(command);
        } finally {
            delete(example);
        }
    }

    private String savedUrl() throws IOException {
        JsonElement address = parse(runCheck(Arrays.asList(config.cliPath, "--json", "config", "show")))
                .get("activeUrl");
        String saved = address == null || !address.isJsonPrimitive() ? "" : address.getAsString().trim();
        if (saved.isEmpty()) {
            throw new IOException("The PerfStation CLI has no server address. Enter the address in the PerfStation "
                    + "settings, or save it with the command: perfstation config set-url <address>");
        }
        return PluginConfig.baseUrl("The server address of the PerfStation CLI", saved);
    }

    /** The CLI has the same rules: at least one certificate, and it ignores a different text in the file. */
    private static void checkCertificate(String path) throws IOException {
        File file = new File(path);
        if (file.length() > MAX_CERTIFICATE_BYTES) {
            // For example a results file. The memory is possibly not sufficient for it.
            throw new IOException("The file " + path + " is too large for a CA certificate");
        }
        String text;
        try {
            text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.ISO_8859_1);
        } catch (IOException | InvalidPathException e) {
            throw new IOException("The plugin cannot read the CA certificate " + path, e);
        }
        Matcher certificates = CERTIFICATE.matcher(text);
        if (!certificates.find()) {
            throw new IOException("The file " + path + " has no CA certificate in the PEM format");
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            do {
                // Not the text of the file: Java 11 refuses a file with spaces at the ends of the lines.
                byte[] certificate = Base64.getMimeDecoder().decode(certificates.group(1));
                factory.generateCertificate(new ByteArrayInputStream(certificate));
            } while (certificates.find());
        } catch (CertificateException | IllegalArgumentException e) {
            throw new IOException("The file " + path + " has a CA certificate that is not valid", e);
        }
    }

    private String runCheck(List<String> command) throws IOException {
        try {
            return run(command, CHECK_LIMIT_SECONDS);
        } catch (FailedException e) {
            throw isStopped(e) ? new IOException("Somebody stopped JMeter during the check of the settings.", e) : e;
        }
    }

    private boolean isStopped(FailedException e) {
        return stopped || STOP_CODES.contains(e.exitCode);
    }

    private static Path fileWithOneSample() throws IOException {
        Sample sample = new Sample();
        sample.timestamp = System.currentTimeMillis();
        sample.label = "check";
        sample.success = true;
        sample.allThreads = 1;
        try (ResultsFile file = new ResultsFile()) {
            file.write(sample);
            return file.path;
        }
    }

    /** The address from the settings, or the address that {@link #check} found in the CLI. */
    String url() {
        return url;
    }

    /** Returns the ID of the test run. */
    String upload(Path file, String note) throws IOException {
        List<String> command = command(file, note);
        command.add(1, "--json");
        JsonElement id = parse(runUpload(command)).get("itemId");
        if (id == null || !id.isJsonPrimitive()) {
            throw new IOException("The answer of the PerfStation CLI has no test run ID");
        }
        return id.getAsString();
    }

    private String runUpload(List<String> command) throws IOException {
        try {
            return run(command, UPLOAD_LIMIT_SECONDS);
        } catch (FailedException e) {
            if (!isStopped(e)) {
                throw e;
            }
            throw new IOException((stopped ? "JMeter stops now, and the upload did not end in time."
                    : "Somebody stopped the upload.") + " PerfStation possibly has the test run, but the command below "
                    + "does not create a second one.", e);
        }
    }

    /** Ends a check or an upload at the end of the JVM. PerfStation possibly has the test run already. */
    void stop() {
        stopped = true;
        Process current = process;
        if (current == null) {
            return;
        }
        current.destroy();
        try {
            if (!current.waitFor(STOP_LIMIT_SECONDS, TimeUnit.SECONDS)) {
                current.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The command for a person who uploads the file later. */
    String describe(Path file, String note) {
        boolean windows = File.separatorChar == '\\';
        return command(file, note).stream().map(part -> quote(part, windows)).collect(Collectors.joining(" "));
    }

    /**
     * On Windows, only double quotes have an effect in all shells. A backslash is a usual character there, but not
     * before a double quote: a program then reads two of them as one.
     */
    static String quote(String part, boolean windows) {
        if (part.matches(windows ? "[\\w@%+=:,./\\\\-]+" : "[\\w@%+=:,./-]+")) {
            return part;
        }
        return windows ? '"' + part.replaceAll("(\\\\*)(\"|\\z)", "$1$1$2").replace("\"", "\\\"") + '"'
                : "'" + part.replace("'", "'\\''") + "'";
    }

    private List<String> command(Path file, String note) {
        List<String> command = new ArrayList<>();
        command.add(config.cliPath);
        command.add("--base-url=" + url);
        command.add("--timeout=" + REQUEST_LIMIT_MS);
        if (config.caCert != null) {
            command.add("--cacert=" + config.caCert);
        }
        command.addAll(Arrays.asList("publish", "--file=" + file, "--format=jmeter-jtl", "--load-generator=jmeter",
                "--project=" + config.project, "--scenario=" + config.scenario,
                "--environment=" + config.environment, "--source-system=perfstation-jmeter-plugin",
                "--source-run-id=" + sourceRunId));
        if (note != null) {
            command.add("--note=" + note);
        }
        if (config.sutVersion != null) {
            command.add("--sut-version=" + config.sutVersion);
        }
        return command;
    }

    private String run(List<String> command, int limitSeconds) throws IOException {
        if (stopped) {
            throw new IOException("JMeter stops now, so the plugin did not start the PerfStation CLI.");
        }
        Path output = ResultsFile.createTemporaryFile("perfstation-cli-", ".out");
        Path errors = ResultsFile.createTemporaryFile("perfstation-cli-", ".err");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectOutput(output.toFile()).redirectError(errors.toFile());
            setEnvironment(builder.environment());
            process = start(builder);
            if (stopped) {
                process.destroyForcibly();
            }
            process.getOutputStream().close();
            waitFor(process, limitSeconds);
            if (process.exitValue() != 0) {
                throw new FailedException(process.exitValue(), message(read(errors)));
            }
            return read(output);
        } finally {
            process = null;
            delete(output);
            delete(errors);
        }
    }

    /** An error here must not hide the result of the CLI. On Windows, a program can still use the file. */
    static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("The plugin cannot delete {}: {}", file, e.toString());
        }
    }

    private Process start(ProcessBuilder builder) throws IOException {
        try {
            return builder.start();
        } catch (IOException e) {
            throw new IOException("The plugin cannot start the PerfStation CLI " + config.cliPath
                    + ". Set the full path of the CLI in the PerfStation settings.", e);
        }
    }

    void setEnvironment(Map<String, String> environment) {
        if (config.apiToken != null) {
            environment.put(TOKEN_VARIABLE, config.apiToken);
        }
        environment.put("PERFSTATION_CLI_NO_UPDATE_CHECK", "1");
        // npm installs the CLI next to Node.js. A JMeter that somebody started from the desktop does not find Node.js.
        // The Node.js of the user has priority: the CLI then runs as in the terminal of the user.
        File directory = new File(config.cliPath).getParentFile();
        if (directory != null) {
            String name = environment.keySet().stream().filter("PATH"::equalsIgnoreCase).findFirst().orElse("PATH");
            String path = environment.get(name);
            environment.put(name, path == null || path.isEmpty()
                    ? directory.getPath() : path + File.pathSeparator + directory);
        }
    }

    private static void waitFor(Process process, int limitSeconds) throws IOException {
        try {
            if (process.waitFor(limitSeconds, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Somebody stopped the PerfStation CLI", e);
        }
        process.destroyForcibly();
        throw new IOException("The PerfStation CLI did not end in " + limitSeconds + " seconds");
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
    }

    /**
     * With {@code --json}, the CLI writes {@code {"error":{"code":…,"message":…}}} in one line. It can write a warning
     * before this line, for example about an address without TLS.
     */
    private static String message(String errors) {
        String text = errors;
        String json = Arrays.stream(errors.split("\\R")).filter(line -> line.startsWith("{")).findFirst().orElse("");
        try {
            JsonObject error = parse(json).getAsJsonObject("error");
            // The CLI knows only its environment variable, not the token in the settings of the plugin.
            text = "unauthorized".equals(error.get("code").getAsString())
                    ? "PerfStation did not accept the API token." : error.get("message").getAsString();
        } catch (IOException | RuntimeException e) {
            // The text is not from the CLI, but for example from Node.js.
            Matcher error = NODE_ERROR.matcher(errors);
            if (error.find()) {
                text = error.group(2) + " stopped with an error. Possibly the CLI needs a different version of Node.js. "
                        + error.group(1);
            }
        }
        return text.length() <= MAX_MESSAGE ? text : text.substring(0, MAX_MESSAGE) + "…";
    }

    private static JsonObject parse(String json) throws IOException {
        try {
            JsonObject object = new Gson().fromJson(json, JsonObject.class);
            if (object != null) {
                return object;
            }
        } catch (JsonParseException e) {
            // The message below is also for an empty answer.
        }
        throw new IOException("The answer of the PerfStation CLI is not a JSON object");
    }
}
