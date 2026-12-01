package ru.nomute.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.io.ByteArrayInputStream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class ServerApplicationTests {

    private static Path tempDataDir;
    private static Path tempStaticDir;
    private static HttpServer mockSidecar;
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final CountDownLatch CLOSE_EVENT_STREAM = new CountDownLatch(1);
    private static final CountDownLatch CLIENT_ABORT_OBSERVED = new CountDownLatch(1);
    private static volatile boolean clientAbortErrored;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) throws Exception {
        tempDataDir = Files.createTempDirectory("nomute-java-test-db");
        tempStaticDir = Files.createTempDirectory("nomute-java-test-static");
        Files.writeString(tempStaticDir.resolve("index.html"), "<!doctype html><meta name=\"hm-build\" content=\"test-build\">NoMute");

        mockSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockSidecar.createContext("/api/search/history", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            String ct = ex.getRequestHeaders().getFirst("Content-Type");
            boolean ok = "POST".equals(ex.getRequestMethod())
                    && ct != null && ct.contains("application/json")
                    && new String(body, StandardCharsets.UTF_8).contains("daft punk");
            ex.getResponseHeaders().set("X-Hub-Handler", "app.api.search.remember_search()");
            respondJson(ex, ok ? 200 : 400, ok ? "{\"ok\":true}" : "{\"detail\":\"bad\"}");
        });
        mockSidecar.createContext("/api/library/albums", ex -> {
            if (!"hm_session=login-token".equals(ex.getRequestHeaders().getFirst("Cookie"))) {
                respondJson(ex, 401, "{\"detail\":\"Требуется вход\"}");
            } else if ("GET".equals(ex.getRequestMethod()) && "q=Earth%2C%20Wind%20%26%20Fire&limit=1".equals(ex.getRequestURI().getRawQuery())) {
                respondJson(ex, 200, "[{\"id\":42,\"title\":\"All 'n All\"}]");
            } else {
                respondJson(ex, 400, "{\"detail\":\"Unexpected request\"}");
            }
        });
        mockSidecar.createContext("/api/uploads", ex -> {
            String contentType = ex.getRequestHeaders().getFirst("Content-Type");
            String payload = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean intact = contentType != null && contentType.contains("boundary=upload-test")
                    && payload.equals("--upload-test\r\nContent-Disposition: form-data; name=\"files\"; filename=\"test.mp3\"\r\nContent-Type: audio/mpeg\r\n\r\n" + "audio".repeat(65536) + "\r\n--upload-test--\r\n");
            respondJson(ex, intact ? 200 : 422, intact ? "{\"ok\":true}" : "{\"detail\":\"multipart body lost\"}");
        });
        mockSidecar.createContext("/share-target", ex -> respondJson(ex, 500, "{\"detail\":\"Java owns this route\"}"));
        mockSidecar.createContext("/app/redirect-test.apk", ex -> {
            ex.getResponseHeaders().set("Location", "/app/artifacts/test.apk");
            ex.sendResponseHeaders(307, -1);
            ex.close();
        });
        mockSidecar.createContext("/api/events", ServerApplicationTests::sendOpenEventStream);
        mockSidecar.createContext("/api/system/health", HttpExchange::close);
        mockSidecar.createContext("/api/uploads/abort-midway", ex -> {
            byte[] buf = new byte[65536];
            ex.getRequestBody().read(buf);
            ex.close();
        });
        mockSidecar.createContext("/api/uploads/reject-early", ex -> {
            ex.getRequestBody().transferTo(OutputStream.nullOutputStream());
            respondJson(ex, 413, "{\"detail\":\"Файл больше 500 МБ: big.flac\"}");
        });
        mockSidecar.createContext("/api/uploads/client-abort", ex -> {
            try {
                byte[] buf = new byte[16384];
                while (ex.getRequestBody().read(buf) != -1) {
                    // Drain until client disconnect propagates through proxy.
                }
            } catch (IOException ignored) {
                clientAbortErrored = true;
            } finally {
                CLIENT_ABORT_OBSERVED.countDown();
                ex.close();
            }
        });
        mockSidecar.createContext("/api/proxy-check", ex -> {
            String te = ex.getRequestHeaders().getFirst("Transfer-Encoding");
            String cl = ex.getRequestHeaders().getFirst("Content-Length");
            String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
            byte[] body = ex.getRequestBody().readAllBytes();
            String json = String.format(
                    "{\"method\":\"%s\",\"len\":%d,\"te\":\"%s\",\"cl\":\"%s\",\"xff\":\"%s\"}",
                    ex.getRequestMethod(),
                    body.length,
                    te == null ? "" : te,
                    cl == null ? "" : cl,
                    xff == null ? "" : xff
            );
            respondJson(ex, 200, json);
        });
        mockSidecar.start();
        int mockPort = mockSidecar.getAddress().getPort();

        registry.add("server.address", () -> "127.0.0.1");
        registry.add("nomute.data-dir", () -> tempDataDir.toString());
        registry.add("nomute.static-dir", () -> tempStaticDir.toString());
        registry.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("nomute.navidrome-url", () -> "http://127.0.0.1:19998");
    }

    @AfterAll
    static void stopSidecar() {
        CLOSE_EVENT_STREAM.countDown();
        CLIENT.shutdownNow();
        if (mockSidecar != null) mockSidecar.stop(0);
    }

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mvc;

    @Test
    void healthzReturnsJavaEngineAndXRayHeaders() throws Exception {
        mvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Server-Engine", "NoMute-Java-21"))
                .andExpect(header().string("X-Exec-Time-Ms", notNullValue()))
                .andExpect(header().string("X-Hub-Handler", containsString("SystemController.healthz()")))
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.engine").value("java"))
                .andExpect(jsonPath("$.web_build").value("test-build"));
    }

    @Test
    void connectInfoListsEndpointsAndAndroidInstructions() throws Exception {
        mvc.perform(get("/api/server/connect"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recommended_web_url", containsString("http")))
                .andExpect(jsonPath("$.apk_url", containsString("/app/latest.apk")))
                .andExpect(jsonPath("$.endpoints", hasSize(greaterThan(0))))
                .andExpect(jsonPath("$.android.steps", hasSize(greaterThan(0))));
    }

    @Test
    void showcaseSeedsDefaultsAndAllowsCreatingItem() throws Exception {
        mvc.perform(get("/api/showcase"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(greaterThan(2))));

        mvc.perform(post("/api/showcase/items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Вечерний Synthwave",
                                  "subtitle": "Подборка сервера для друзей",
                                  "badge": "Плейлист",
                                  "icon": "disc",
                                  "target_path": "/search?q=synthwave"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Вечерний Synthwave"));
    }

    @Test
    void localMusicDetectsOsDirectory() throws Exception {
        mvc.perform(get("/api/server/local-music"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.os_family").isString())
                .andExpect(jsonPath("$.detected_path").isString())
                .andExpect(jsonPath("$.folders").isArray());
    }

    @Test
    void spaIndexServedFromStaticDir() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("text/html")));
    }

    @Test
    void proxyForwardsJsonPostCleanlyOverHttp11() throws Exception {
        var response = CLIENT.send(request("/api/search/history")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"daft punk\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("{\"ok\":true}", response.body());
        assertTrue(response.headers().firstValue("X-Hub-Handler").orElseThrow().contains("remember_search"));
    }

    @Test
    void proxyPreservesLibraryQuerySessionAndUnauthorizedResponse() throws Exception {
        String path = "/api/library/albums?q=Earth%2C%20Wind%20%26%20Fire&limit=1";
        var authorized = CLIENT.send(request(path).header("Cookie", "hm_session=login-token").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, authorized.statusCode());
        assertEquals("[{\"id\":42,\"title\":\"All 'n All\"}]", authorized.body());

        var unauthorized = CLIENT.send(request(path).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthorized.statusCode());
        assertEquals("{\"detail\":\"Требуется вход\"}", unauthorized.body());
    }

    @Test
    void proxyForwardsRawMultipartWithKnownAndChunkedContentLength() throws Exception {
        String payload = "--upload-test\r\nContent-Disposition: form-data; name=\"files\"; filename=\"test.mp3\"\r\nContent-Type: audio/mpeg\r\n\r\n"
                + "audio".repeat(65536) + "\r\n--upload-test--\r\n";
        for (var publisher : java.util.List.of(HttpRequest.BodyPublishers.ofString(payload),
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(payload.getBytes(StandardCharsets.UTF_8))))) {
            var response = CLIENT.send(request("/api/uploads").header("Content-Type", "multipart/form-data; boundary=upload-test")
                    .POST(publisher).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertEquals("{\"ok\":true}", response.body());
        }
    }

    @Test
    void shareTargetRedirectsInJavaWithAndWithoutAHubCookie() throws Exception {
        var form = HttpRequest.BodyPublishers.ofString("--test\r\nContent-Disposition: form-data; name=\"text\"\r\n\r\nshared song\r\n--test--\r\n");
        var share = request("/share-target").header("Content-Type", "multipart/form-data; boundary=test").POST(form);
        var guest = CLIENT.send(share.build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(303, guest.statusCode());
        assertEquals("/#/login?next=share", guest.headers().firstValue("Location").orElseThrow());

        var signedIn = CLIENT.send(share.header("Cookie", "hm_session=login-token").build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(303, signedIn.statusCode());
        assertEquals("/#/share?fallback=1", signedIn.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void proxyPreservesRedirectWithoutFollowingIt() throws Exception {
        var response = CLIENT.send(request("/app/redirect-test.apk").build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(307, response.statusCode());
        assertEquals("/app/artifacts/test.apk", response.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void proxyFlushesSseWhileHubKeepsTheStreamOpen() {
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
                var response = CLIENT.send(request("/api/events").build(), HttpResponse.BodyHandlers.ofInputStream());
                try (var lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    assertEquals(200, response.statusCode());
                    assertEquals("text/event-stream", response.headers().firstValue("Content-Type").orElseThrow());
                    assertEquals("data: {\"kind\":\"changed\"}", lines.readLine());
                    assertEquals("", lines.readLine());
                }
            });
        } finally {
            CLOSE_EVENT_STREAM.countDown();
        }
    }

    @Test
    void proxyReportsHubConnectionFailureAsJsonBadGateway() throws Exception {
        var response = CLIENT.send(request("/api/system/health").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(502, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        assertEquals("{\"detail\":\"Медиа-воркер (Python Hub sidecar) недоступен\"}", response.body());
    }

    @Test
    void proxyForwardsEmptyPostWithoutChunkedEncoding() throws Exception {
        var response = CLIENT.send(
                request("/api/proxy-check").POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, response.statusCode());
        assertEquals("{\"method\":\"POST\",\"len\":0,\"te\":\"\",\"cl\":\"0\",\"xff\":\"127.0.0.1\"}", response.body());
    }

    @Test
    void proxyPreservesForwardedClientIpAcrossTomcatRemoteIpValve() throws Exception {
        // Loopback is a trusted proxy under server.forward-headers-strategy=native: Tomcat resolves
        // X-Forwarded-For into remoteAddr and strips the header, so the proxy must re-emit it for Hub.
        var response = CLIENT.send(
                request("/api/proxy-check").header("X-Forwarded-For", "198.51.100.10").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, response.statusCode());
        assertEquals("{\"method\":\"GET\",\"len\":0,\"te\":\"\",\"cl\":\"\",\"xff\":\"198.51.100.10\"}", response.body());
    }

    @Test
    void proxyHandlesMidUploadSidecarAbortCleanly() throws Exception {
        byte[] chunk = new byte[4 * 1024 * 1024];
        var response = CLIENT.send(
                request("/api/uploads/abort-midway")
                        .header("Content-Type", "multipart/form-data; boundary=abort-test")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(chunk))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(502, response.statusCode());
        assertEquals("{\"detail\":\"Медиа-воркер (Python Hub sidecar) недоступен\"}", response.body());

        // Proxy remains healthy after an aborted upload.
        var followUp = CLIENT.send(request("/api/proxy-check").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, followUp.statusCode());
    }

    @Test
    void proxyForwardsEarlyUploadRejectionFromSidecar() throws Exception {
        byte[] chunk = new byte[2 * 1024 * 1024];
        var response = CLIENT.send(
                request("/api/uploads/reject-early")
                        .header("Content-Type", "multipart/form-data; boundary=reject-test")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(chunk))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(413, response.statusCode());
        assertEquals("{\"detail\":\"Файл больше 500 МБ: big.flac\"}", response.body());
    }

    @Test
    void proxyClosesUpstreamStreamWhenClientAbortsUpload() throws Exception {
        try (Socket raw = new Socket("127.0.0.1", port)) {
            raw.setSoTimeout(3000);
            OutputStream out = raw.getOutputStream();
            String headers = "POST /api/uploads/client-abort HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Content-Type: multipart/form-data; boundary=client-abort\r\n"
                    + "Content-Length: 16777216\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(new byte[131072]);
            out.flush();
        }
        assertTrue(CLIENT_ABORT_OBSERVED.await(5, TimeUnit.SECONDS), "Upstream sidecar should see abort promptly");
        // Either sidecar saw IOException or EOF on truncated upstream body; either way proxy stays healthy.
        var followUp = CLIENT.send(request("/api/proxy-check").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, followUp.statusCode());
        assertTrue(clientAbortErrored || CLIENT_ABORT_OBSERVED.getCount() == 0);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5));
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }

    private static void sendOpenEventStream(HttpExchange exchange) throws IOException {
        try {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("data: {\"kind\":\"changed\"}\n\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            CLOSE_EVENT_STREAM.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }
}
