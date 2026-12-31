package com.perfstation.jmeter;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.function.UnaryOperator;

/** The validated parameters of the Backend Listener. */
final class PluginConfig {

    static final String URL = "perfstation.url";
    static final String LISTENER_URL = "perfstation.listener.url";
    static final String API_TOKEN = "perfstation.api.token";
    static final String PROJECT = "perfstation.project";
    static final String SCENARIO = "perfstation.scenario";
    static final String ENVIRONMENT = "perfstation.environment";
    static final String SUT_VERSION = "perfstation.sut.version";
    static final String NOTE = "perfstation.note";
    static final String BATCH_SIZE = "perfstation.batch.size";
    static final String CA_CERT = "perfstation.ca.cert";

    static final String SEND = "perfstation.send";
    /** Only a JMeter property, not a parameter of the listener. Other plugins read it too. */
    static final String CLI_PATH = "perfstation.cliPath";

    static final String API_TOKEN_VARIABLE = "PERFSTATION_API_TOKEN";
    static final int MAX_BATCH_SIZE = 500;
    /** The limit of PerfStation for the names of a project, a scenario and an environment. */
    static final int MAX_NAME_LENGTH = 50;

    /** Null when the CLI uses its own address. */
    final String url;
    final String listenerUrl;
    final String apiToken;
    final String project;
    final String scenario;
    final String environment;
    final String sutVersion;
    final String note;
    final int batchSize;
    final String caCert;
    final SendMode sendMode;
    final String cliPath;

    PluginConfig(UnaryOperator<String> parameters, UnaryOperator<String> environmentVariables) {
        sendMode = SendMode.of(optional(parameters, SEND));
        String address = sendMode == SendMode.AFTER_TEST ? optional(parameters, URL) : required(parameters, URL);
        url = address == null ? null : baseUrl("The parameter " + URL, address);
        String listener = optional(parameters, LISTENER_URL);
        listenerUrl = listener == null ? url : baseUrl("The parameter " + LISTENER_URL, listener);
        String token = optional(parameters, API_TOKEN);
        apiToken = token == null ? optional(environmentVariables, API_TOKEN_VARIABLE) : token;
        boolean cliHasToken = sendMode == SendMode.AFTER_TEST
                && optional(environmentVariables, PerfStationCli.TOKEN_VARIABLE) != null;
        if (apiToken == null && !cliHasToken) {
            throw new IllegalArgumentException("Set the environment variable " + API_TOKEN_VARIABLE
                    + " or the parameter " + API_TOKEN);
        }
        project = required(parameters, PROJECT);
        scenario = required(parameters, SCENARIO);
        environment = required(parameters, ENVIRONMENT);
        sutVersion = optional(parameters, SUT_VERSION);
        note = optional(parameters, NOTE);
        batchSize = batchSize(optional(parameters, BATCH_SIZE));
        caCert = optional(parameters, CA_CERT);
        String cli = optional(parameters, CLI_PATH);
        cliPath = cli == null ? "perfstation" : expandHome(cli);
    }

    static String expandHome(String path) {
        return path.startsWith("~/") ? System.getProperty("user.home") + path.substring(1) : path;
    }

    private static String optional(UnaryOperator<String> source, String name) {
        String value = source.apply(name);
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    private static String required(UnaryOperator<String> source, String name) {
        String value = optional(source, name);
        if (value == null) {
            throw new IllegalArgumentException("Set the parameter " + name);
        }
        return value;
    }

    /** @param name the start of the error message */
    static String baseUrl(String name, String value) {
        try {
            URI uri = new URI(value);
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            String authority = uri.getRawAuthority() == null ? "" : uri.getRawAuthority();
            if (authority.contains("@")) {
                // The plugin writes the address to the log and to the console.
                throw new IllegalArgumentException(name + " must not have a user name or a password");
            }
            // Java finds no host in a name with an underscore, but a service of Docker Compose can have such a name.
            boolean hasHost = uri.getHost() != null || authority.matches("[\\w.-]+(:\\d+)?");
            if (http && hasHost && uri.getQuery() == null && uri.getFragment() == null) {
                return value.replaceAll("/+$", "");
            }
        } catch (URISyntaxException e) {
            // The message below explains the correct format.
        }
        throw new IllegalArgumentException(name
                + " must be an HTTP or HTTPS address, for example https://perfstation.example.com");
    }

    private static int batchSize(String value) {
        try {
            int size = value == null ? MAX_BATCH_SIZE : Integer.parseInt(value);
            if (size >= 1 && size <= MAX_BATCH_SIZE) {
                return size;
            }
        } catch (NumberFormatException e) {
            // The message below explains the correct format.
        }
        throw new IllegalArgumentException("The parameter " + BATCH_SIZE + " must be a number from 1 to "
                + MAX_BATCH_SIZE);
    }
}
