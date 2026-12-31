package com.perfstation.jmeter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class PerfStationApiTest {

    private static final String STORE_PASSWORD = "test-store";

    @TempDir
    Path directory;

    @Test
    void sendsTheOptionalFieldsOfTheRun() throws Exception {
        try (FakePerfStation server = new FakePerfStation();
                PerfStationApi api = new PerfStationApi(FakePerfStation.config(server.url(),
                        PluginConfig.SUT_VERSION, "1.2.3", PluginConfig.NOTE, "nightly"))) {
            api.startRun();

            JsonObject start = server.requests.get(0).body;
            assertEquals("1.2.3", start.get("sutVersion").getAsString());
            assertEquals("nightly", start.get("note").getAsString());
        }
    }

    @Test
    void sendsSamplesToTheListenerAddress() throws Exception {
        try (FakePerfStation backend = new FakePerfStation();
                FakePerfStation listener = new FakePerfStation();
                PerfStationApi api = new PerfStationApi(
                        FakePerfStation.config(backend.url(), PluginConfig.LISTENER_URL, listener.url()))) {
            api.startRun();
            Sample sample = new Sample();
            sample.label = "GET /health";

            assertEquals(Delivery.STORED, api.sendBatch(api.encodeBatch(Collections.singletonList(sample))));
            assertEquals(Collections.singletonList("GET /health"), listener.stored);
            assertEquals(1, backend.requests.size());
        }
    }

    @Test
    void sendsNoStartRequestAfterTheCancel() throws Exception {
        try (FakePerfStation server = new FakePerfStation();
                PerfStationApi cancelled = new PerfStationApi(server.config());
                PerfStationApi started = new PerfStationApi(server.config())) {
            assertTrue(cancelled.cancelStart());
            assertThrows(PerfStationApi.RefusedException.class, cancelled::startRun);
            assertEquals(0, server.requests.size());

            started.startRun();
            assertFalse(started.cancelStart());
            started.startRun();
            assertEquals(2, server.requests.size());
        }
    }

    @Test
    void trustsOnlyTheGivenCertificate() throws Exception {
        Path store = directory.resolve("server.p12");
        Path certificate = directory.resolve("server.pem");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "RSA", "-dname", "CN=127.0.0.1", "-ext",
                "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", store.toString());
        keytool("-exportcert", "-rfc", "-alias", "server", "-keystore", store.toString(), "-file",
                certificate.toString());

        try (FakePerfStation server = FakePerfStation.withTls(serverContext(store))) {
            try (PerfStationApi api = new PerfStationApi(
                    FakePerfStation.config(server.url(), PluginConfig.CA_CERT, certificate.toString()))) {
                api.startRun();
                assertEquals(1, server.requests.size());
            }
            try (PerfStationApi api = new PerfStationApi(server.config())) {
                assertThrows(SSLException.class, api::startRun);
                assertEquals(1, server.requests.size());
            }
        }
    }

    @Test
    void refusesAFileWithoutACertificate() throws Exception {
        String empty = Files.createFile(directory.resolve("empty.pem")).toString();
        String missing = directory.resolve("missing.pem").toString();

        for (String file : new String[] {empty, missing}) {
            PluginConfig config = FakePerfStation.config("https://127.0.0.1", PluginConfig.CA_CERT, file);
            String message = assertThrows(IOException.class, () -> new PerfStationApi(config)).getMessage();
            assertTrue(message.contains(file), message);
        }
    }

    private static SSLContext serverContext(Path store) throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream file = Files.newInputStream(store)) {
            keys.load(file, STORE_PASSWORD.toCharArray());
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, STORE_PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    private static void keytool(String... arguments) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(Arrays.asList(arguments));
        command.addAll(Arrays.asList("-storepass", STORE_PASSWORD));
        assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor());
    }
}
