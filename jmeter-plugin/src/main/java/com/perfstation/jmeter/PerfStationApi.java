package com.perfstation.jmeter;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.ssl.SSLContexts;
import org.apache.http.util.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The HTTP requests to the PerfStation backend and listener. One HTTP client serves the full test run. */
class PerfStationApi implements Closeable {

    /** The note field of a test run in the PerfStation API. */
    static final int MAX_NOTE_LENGTH = 150;
    /** The test did not complete, or the samples in PerfStation are not complete. */
    static final String INCOMPLETE = "incomplete";
    private static final String FAILED = "failed";

    private static final Logger log = LoggerFactory.getLogger(PerfStationApi.class);
    private static final Gson GSON = new Gson();
    private static final String TOKEN_HEADER = "x-access-token";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int RESPONSE_TIMEOUT_MS = 30_000;
    /** Shorter than the keep-alive time of the PerfStation servers, so they do not close a connection in use. */
    private static final long KEEP_ALIVE_MS = 15_000;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_LOGGED_ANSWER = 300;

    private final PluginConfig config;
    private final String startBody;
    private final CloseableHttpClient client;
    private volatile String itemId;
    private volatile String ingestionToken;
    // The lock of these two values is this object.
    private boolean startSent;
    private boolean startCancelled;

    PerfStationApi(PluginConfig config) throws IOException, GeneralSecurityException {
        this.config = config;
        JsonObject start = new JsonObject();
        start.addProperty("environment", config.environment);
        // The identity makes the start request repeatable: the same request returns the same test run.
        start.addProperty("sourceSystem", "perfstation-jmeter-plugin");
        start.addProperty("sourceRunId", UUID.randomUUID().toString());
        if (config.note != null) {
            start.addProperty("note", config.note);
        }
        if (config.sutVersion != null) {
            start.addProperty("sutVersion", config.sutVersion);
        }
        startBody = GSON.toJson(start);

        client = HttpClientBuilder.create()
                .useSystemProperties()
                .setConnectionManager(connections(config.caCert))
                // A repeated batch writes duplicate samples, so the client must not repeat a request on its own.
                .disableAutomaticRetries()
                // A redirect must not send a token to a different server.
                .disableRedirectHandling()
                .disableCookieManagement()
                .setUserAgent("perfstation-jmeter-plugin")
                .setKeepAliveStrategy((response, context) -> KEEP_ALIVE_MS)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectTimeout(CONNECT_TIMEOUT_MS)
                        .setConnectionRequestTimeout(CONNECT_TIMEOUT_MS)
                        .setSocketTimeout(RESPONSE_TIMEOUT_MS)
                        .build())
                .build();
    }

    private static PoolingHttpClientConnectionManager connections(String caCert)
            throws IOException, GeneralSecurityException {
        SSLConnectionSocketFactory tls = caCert == null
                ? SSLConnectionSocketFactory.getSystemSocketFactory()
                : new SSLConnectionSocketFactory(
                        SSLContexts.custom().loadTrustMaterial(trustStore(caCert), null).build());
        PoolingHttpClientConnectionManager connections = new PoolingHttpClientConnectionManager(
                RegistryBuilder.<ConnectionSocketFactory>create()
                        .register("http", PlainConnectionSocketFactory.getSocketFactory())
                        .register("https", tls)
                        .build());
        // Examine each connection before use: a batch on a connection that the server closed has an unknown result.
        connections.setValidateAfterInactivity(1);
        return connections;
    }

    private static KeyStore trustStore(String caCert) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (InputStream file = new FileInputStream(caCert)) {
            int index = 0;
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(file)) {
                store.setCertificateEntry("perfstation-" + index++, certificate);
            }
        }
        if (store.size() == 0) {
            throw new IOException("The file " + caCert + " has no certificate");
        }
        return store;
    }

    /** Creates the test run. A second call returns the same test run with a new ingestion token. */
    void startRun() throws IOException {
        JsonObject run = parse(callWithRetries(this::startRequest));
        String id = string(run, "itemId");
        String token = string(run, "ingestionToken");
        if (id == null) {
            throw new IOException("The answer has no test run ID. Examine the parameter " + PluginConfig.URL);
        }
        if (itemId != null && !itemId.equals(id)) {
            // Somebody deleted the test run, and PerfStation created a new one. Do not leave it in progress.
            endEmptyRun(id);
            throw new RunClosedException();
        }
        if (token == null) {
            throw new RunClosedException();
        }
        itemId = id;
        ingestionToken = token;
    }

    private HttpUriRequest startRequest() {
        HttpPost request = new HttpPost(itemsUrl() + "/start-async");
        request.setEntity(new ByteArrayEntity(startBody.getBytes(StandardCharsets.UTF_8), ContentType.APPLICATION_JSON) {
            @Override
            public void writeTo(OutputStream output) throws IOException {
                beforeStartIsSent();
                super.writeTo(output);
            }
        });
        return withApiToken(request);
    }

    private synchronized void beforeStartIsSent() throws RefusedException {
        if (startCancelled) {
            throw new RefusedException("JMeter stops now, so the plugin did not create a test run");
        }
        startSent = true;
    }

    /**
     * Returns true when no start request left this computer, for example because there is no connection. The plugin then
     * does not send it any more, so there is no test run.
     */
    synchronized boolean cancelStart() {
        startCancelled = !startSent;
        return startCancelled;
    }

    private void endEmptyRun(String id) {
        try {
            stopRun(id, INCOMPLETE);
        } catch (IOException e) {
            log.warn("The empty test run {} possibly stays in progress: {}", id, e.toString());
        }
    }

    String itemId() {
        return itemId;
    }

    String runUrl() {
        return runUrl(config.url, config, itemId);
    }

    static String runUrl(String url, PluginConfig config, String itemId) {
        return url + "/project/" + encode(config.project) + "/scenario/" + encode(config.scenario)
                + "/item/" + itemId;
    }

    byte[] encodeBatch(List<Sample> samples) {
        return GSON.toJson(new Batch(itemId, samples)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Sends a request without samples. The listener refuses it and stores nothing, so it is safe at all times.
     * A proxy gives the same answer for a listener that is not available and for a batch with an unknown result.
     */
    boolean isListenerAvailable() {
        Delivery delivery = post(encodeBatch(Collections.emptyList()), Delivery.REJECTED);
        return delivery != Delivery.UNKNOWN && delivery != Delivery.NOT_SENT && delivery != Delivery.NOT_FROM_LISTENER;
    }

    Delivery sendBatch(byte[] batch) {
        return post(batch, Delivery.STORED);
    }

    private Delivery post(byte[] batch, Delivery expected) {
        HttpPost request = new HttpPost(config.listenerUrl + "/api/v1/test-run/log-samples");
        request.setHeader(TOKEN_HEADER, ingestionToken);
        BatchEntity entity = new BatchEntity(batch);
        request.setEntity(entity);
        try {
            Answer answer = execute(request);
            Delivery delivery = delivery(answer.status);
            if (delivery != expected) {
                log.warn("The answer of the PerfStation listener: {}", answer);
            }
            return delivery;
        } catch (IOException e) {
            log.warn("The request to the PerfStation listener failed: {}", e.toString());
            return entity.sendStarted ? Delivery.UNKNOWN : Delivery.NOT_SENT;
        }
    }

    private static Delivery delivery(int status) {
        switch (status) {
            case 201:
                return Delivery.STORED;
            case 403:
                return Delivery.UNAUTHORIZED;
            case 409:
                return Delivery.RUN_CLOSED;
            case 408:
                // A proxy can send this after it gave the batch to the listener.
                return Delivery.UNKNOWN;
            case 413:
                return Delivery.TOO_LARGE;
            case 429:
                return Delivery.NOT_SENT;
            default:
                if (status < 300) {
                    // The listener confirms a batch only with 201.
                    return Delivery.NOT_FROM_LISTENER;
                }
                return status < 500 ? Delivery.REJECTED : Delivery.UNKNOWN;
        }
    }

    /** Ends the test run. A null status means that the plugin does not know how the test ended. */
    void stopRun(String status) throws IOException {
        stopRun(itemId, status);
    }

    private void stopRun(String id, String status) throws IOException {
        JsonObject body = new JsonObject();
        if (status != null) {
            body.addProperty("status", status);
        }
        callWithRetries(() -> jsonRequest(new HttpPost(itemsUrl() + "/" + id + "/stop-async"), GSON.toJson(body)));
    }

    /**
     * Sets the test execution, also of a test run that somebody else ended: {@link #stopRun} has no effect then.
     * Adds a text to the note. Returns false when the note has no space for it.
     */
    boolean markIncomplete(String text) throws IOException {
        // The update replaces these fields, so send back the values that a user possibly changed during the test.
        JsonObject stored = parse(callWithRetries(() -> withApiToken(new HttpGet(itemUrl()))));
        String note = string(stored, "note");
        String newNote = note == null || note.isEmpty() ? text : note + " | " + text;
        boolean hasSpace = newNote.length() <= MAX_NOTE_LENGTH;
        JsonObject update = new JsonObject();
        for (String field : new String[] {"environment", "hostname", "name"}) {
            update.add(field, stored.get(field));
        }
        update.addProperty("note", hasSpace ? newNote : note);
        if (!FAILED.equals(string(stored, "status"))) {
            update.addProperty("status", INCOMPLETE);
        }
        callWithRetries(() -> jsonRequest(new HttpPut(itemUrl()), GSON.toJson(update)));
        return hasSpace;
    }

    @Override
    public void close() throws IOException {
        client.close();
    }

    private String itemsUrl() {
        return config.url + "/api/v1/projects/" + encode(config.project) + "/scenarios/" + encode(config.scenario)
                + "/items";
    }

    private String itemUrl() {
        return itemsUrl() + "/" + itemId;
    }

    private HttpUriRequest withApiToken(HttpUriRequest request) {
        request.setHeader(TOKEN_HEADER, config.apiToken);
        return request;
    }

    private HttpUriRequest jsonRequest(HttpEntityEnclosingRequestBase request, String body) {
        request.setEntity(new ByteArrayEntity(body.getBytes(StandardCharsets.UTF_8), ContentType.APPLICATION_JSON));
        return withApiToken(request);
    }

    /** Use this only for a request that has the same effect when the server receives it again. */
    private String callWithRetries(RequestFactory request) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                return call(request.create());
            } catch (RefusedException e) {
                throw e;
            } catch (IOException e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                log.warn("A request to PerfStation failed, the plugin tries again: {}", e.toString());
                pause(attempt);
            }
        }
    }

    private static void pause(int seconds) throws IOException {
        try {
            TimeUnit.SECONDS.sleep(seconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    private String call(HttpUriRequest request) throws IOException {
        Answer answer = execute(request);
        if (answer.status >= 200 && answer.status < 300) {
            if (!answer.body.trim().isEmpty()) {
                // A proxy can show its maintenance page with HTTP 200.
                parse(answer.body);
            }
            return answer.body;
        }
        String message = request.getMethod() + " " + request.getURI() + " failed: " + answer;
        if (answer.status >= 500 || answer.status == 429) {
            throw new IOException(message);
        }
        throw new RefusedException(message);
    }

    private Answer execute(HttpUriRequest request) throws IOException {
        try (CloseableHttpResponse response = client.execute(request)) {
            String body = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            return new Answer(response.getStatusLine().getStatusCode(), body);
        } catch (SSLException e) {
            throw isNotTrusted(e) ? new SSLException(notTrusted(request.getURI().getAuthority()), e) : e;
        }
    }

    /** Not for an expired certificate or a different host name: a CA certificate does not help there. */
    private static boolean isNotTrusted(SSLException e) {
        Throwable cause = e;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause instanceof CertPathBuilderException;
    }

    private String notTrusted(String server) {
        String problem = "Java cannot verify the certificate of the server " + server;
        if (config.caCert != null) {
            return problem + " with the file " + config.caCert + ". Examine the CA certificate in the PerfStation "
                    + "settings or the parameter " + PluginConfig.CA_CERT;
        }
        return problem + ". If it is a self-signed certificate or a certificate from your own certificate authority, "
                + "set the CA certificate in the PerfStation settings or the parameter " + PluginConfig.CA_CERT;
    }

    private static JsonObject parse(String body) throws IOException {
        try {
            JsonObject json = GSON.fromJson(body, JsonObject.class);
            if (json != null) {
                return json;
            }
        } catch (JsonParseException e) {
            // Do not add the body or the cause to the message: the body can contain a token.
        }
        throw new IOException("The answer is not from the PerfStation API. Examine the parameter " + PluginConfig.URL);
    }

    private static String string(JsonObject json, String field) {
        return json.has(field) && json.get(field).isJsonPrimitive() ? json.get(field).getAsString() : null;
    }

    private static String encode(String pathSegment) {
        try {
            return URLEncoder.encode(pathSegment, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private interface RequestFactory {
        HttpUriRequest create();
    }

    private static final class Batch {
        final String itemId;
        final List<Sample> samples;

        Batch(String itemId, List<Sample> samples) {
            this.itemId = itemId;
            this.samples = samples;
        }
    }

    /** Knows if a part of the batch left this computer. If not, the listener cannot have the batch. */
    private static final class BatchEntity extends ByteArrayEntity {
        private boolean sendStarted;

        BatchEntity(byte[] content) {
            super(content, ContentType.APPLICATION_JSON);
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            sendStarted = true;
            super.writeTo(output);
        }
    }

    private final class Answer {
        final int status;
        final String body;

        Answer(int status, String body) {
            this.status = status;
            this.body = body;
        }

        /** The text is for the log, so it must not contain a token. */
        @Override
        public String toString() {
            String text = body.replace(config.apiToken, "***");
            if (ingestionToken != null) {
                text = text.replace(ingestionToken, "***");
            }
            return "HTTP " + status + " " + text.substring(0, Math.min(text.length(), MAX_LOGGED_ANSWER));
        }
    }

    /** PerfStation refused the request. The same request fails again. */
    static class RefusedException extends IOException {
        RefusedException(String message) {
            super(message);
        }
    }

    /** The test run does not accept samples any more. */
    static final class RunClosedException extends RefusedException {
        RunClosedException() {
            super("The test run does not accept samples");
        }
    }
}
