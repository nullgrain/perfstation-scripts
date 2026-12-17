package com.perfstation.jmeter;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** An HTTP server with the PerfStation endpoints that the plugin uses. */
final class FakePerfStation implements AutoCloseable {

    static final String API_TOKEN = "at-secret-api-token";
    static final String ITEM_ID = "00000000-0000-4000-8000-000000000001";
    static final int CLOSE_WITHOUT_ANSWER = -1;

    static final class Request {
        final String method;
        final String path;
        final String token;
        final JsonObject body;

        Request(String method, String path, String token, JsonObject body) {
            this.method = method;
            this.path = path;
            this.token = token;
            this.body = body;
        }
    }

    final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
    /** Labels of the samples that the listener confirmed. */
    final List<String> stored = Collections.synchronizedList(new ArrayList<>());
    /** Status codes of the next batches. An empty queue means 201. */
    final Deque<Integer> batchStatuses = new ArrayDeque<>();
    final Deque<Integer> startStatuses = new ArrayDeque<>();
    volatile int maxBatchSamples = Integer.MAX_VALUE;
    volatile String note;
    volatile String status = "none";
    /** The time that the listener needs for a batch. */
    volatile long batchDelayMs;
    volatile boolean closeConnections;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpServer server;
    private int tokens;

    FakePerfStation() throws IOException {
        this(0);
    }

    FakePerfStation(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String url() {
        return "http://127.0.0.1:" + port();
    }

    PluginConfig config() {
        return config(url());
    }

    static PluginConfig config(String url) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put(PluginConfig.URL, url);
        parameters.put(PluginConfig.PROJECT, "shop");
        parameters.put(PluginConfig.SCENARIO, "check out/1");
        parameters.put(PluginConfig.ENVIRONMENT, "staging");
        parameters.put(PluginConfig.API_TOKEN, API_TOKEN);
        return new PluginConfig(parameters::get, name -> null);
    }

    List<Request> requests(String pathEnd) {
        List<Request> found = new ArrayList<>();
        synchronized (requests) {
            for (Request request : requests) {
                if (request.path.endsWith(pathEnd)) {
                    found.add(request);
                }
            }
        }
        return found;
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        JsonObject body = new Gson().fromJson(read(exchange.getRequestBody()), JsonObject.class);
        String token = exchange.getRequestHeaders().getFirst("x-access-token");
        requests.add(new Request(exchange.getRequestMethod(), path, token, body));
        if (path.equals("/api/v1/test-run/log-samples")) {
            handleBatch(exchange, body);
        } else if (path.endsWith("/start-async")) {
            int status = startStatuses.isEmpty() ? 201 : startStatuses.poll();
            answer(exchange, status, status == 201
                    ? "{\"itemId\":\"" + ITEM_ID + "\",\"ingestionToken\":\"" + ingestionToken(++tokens) + "\"}"
                    : "{\"message\":\"bad token " + token + "\"}");
        } else if (exchange.getRequestMethod().equals("GET")) {
            JsonObject item = new JsonObject();
            item.addProperty("environment", "staging");
            item.addProperty("name", "changed during the test");
            item.addProperty("note", note);
            item.addProperty("status", status);
            answer(exchange, 200, item.toString());
        } else {
            answer(exchange, 200, "");
        }
    }

    static String ingestionToken(int number) {
        return "secret-ingestion-token-" + number;
    }

    private void handleBatch(HttpExchange exchange, JsonObject body) throws IOException {
        int samples = body.getAsJsonArray("samples").size();
        try {
            Thread.sleep(batchDelayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int status = batchStatuses.isEmpty() ? 201 : batchStatuses.poll();
        if (samples > maxBatchSamples) {
            status = 413;
        } else if (samples == 0 && status == 201) {
            status = 400;
        }
        if (status == CLOSE_WITHOUT_ANSWER) {
            exchange.close();
            return;
        }
        if (status == 201) {
            body.getAsJsonArray("samples").forEach(s -> stored.add(s.getAsJsonObject().get("label").getAsString()));
        }
        answer(exchange, status, "");
    }

    private void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        if (closeConnections) {
            // Closes the connection without the header "Connection: close".
            exchange.close();
        } else {
            exchange.getResponseBody().close();
        }
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] part = new byte[8192];
        for (int length = input.read(part); length >= 0; length = input.read(part)) {
            output.write(part, 0, length);
        }
        return output.toString("UTF-8");
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
