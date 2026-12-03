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
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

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

    private static final String TEST_HUB_SECRET = "test-hub-secret-for-java";
    private static Path tempDataDir;
    private static Path tempStaticDir;
    private static HttpServer mockSidecar;
    private static HttpServer mockNavidrome;
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final CountDownLatch CLOSE_EVENT_STREAM = new CountDownLatch(1);
    private static final CountDownLatch CLIENT_ABORT_OBSERVED = new CountDownLatch(1);
    private static final AtomicInteger INTERNAL_SESSION_CALLS = new AtomicInteger();
    private static final AtomicReference<String> NAVIDROME_MODE = new AtomicReference<>("ok");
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
        mockSidecar.createContext("/internal/session", ex -> {
            INTERNAL_SESSION_CALLS.incrementAndGet();
            String expectedKey = hmacHex(TEST_HUB_SECRET, "nomute-internal-auth-v1");
            String providedKey = ex.getRequestHeaders().getFirst("X-NoMute-Internal-Key");
            if (!expectedKey.equals(providedKey)) {
                respondJson(ex, 403, "{\"detail\":\"Forbidden\"}");
                return;
            }
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            if ("hm_session=valid-session".equals(cookie)) {
                respondJson(ex, 200, "{\"id\":1,\"username\":\"alice\",\"password\":\"pw-alice\",\"is_admin\":false}");
            } else if ("hm_session=expired-session".equals(cookie)) {
                respondJson(ex, 401, "{\"detail\":\"Сессия истекла, войдите снова\"}");
            } else {
                respondJson(ex, 401, "{\"detail\":\"Требуется вход\"}");
            }
        });
        mockSidecar.start();
        int mockPort = mockSidecar.getAddress().getPort();

        mockNavidrome = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockNavidrome.createContext("/rest/getArtists", ex -> {
            String mode = NAVIDROME_MODE.get();
            if ("down".equals(mode)) {
                ex.close();
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            String user = q.get("u");
            String salt = q.get("s");
            String token = q.get("t");
            String expectedToken = md5Hex("pw-alice" + (salt == null ? "" : salt));
            if (!"alice".equals(user) || !"1.16.1".equals(q.get("v")) || !"nomute-java".equals(q.get("c"))
                    || !"json".equals(q.get("f")) || salt == null || !expectedToken.equals(token)) {
                respondJson(ex, 200, "{\"subsonic-response\":{\"status\":\"failed\",\"error\":{\"code\":40,\"message\":\"Wrong username or password\"}}}");
                return;
            }
            if ("error-50".equals(mode)) {
                respondJson(ex, 200, "{\"subsonic-response\":{\"status\":\"failed\",\"error\":{\"code\":50,\"message\":\"Not authorized\"}}}");
                return;
            }
            respondJson(ex, 200, """
                    {
                      "subsonic-response": {
                        "status": "ok",
                        "artists": {
                          "index": [
                            {
                              "name": "K",
                              "artist": [
                                {"id": "ar1", "name": "Кино", "albumCount": 3, "coverArt": "ar-1 2/3", "starred": "2026-10-01T10:00:00Z"},
                                {"id": "ar2", "name": "Кто-то", "albumCount": 0}
                              ]
                            }
                          ]
                        }
                      }
                    }
                    """);
        });
        mockNavidrome.start();
        int navidromePort = mockNavidrome.getAddress().getPort();

        registry.add("server.address", () -> "127.0.0.1");
        registry.add("nomute.data-dir", () -> tempDataDir.toString());
        registry.add("nomute.static-dir", () -> tempStaticDir.toString());
        registry.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + navidromePort);
        registry.add("nomute.hub-secret-key", () -> TEST_HUB_SECRET);
    }

    @AfterAll
    static void stopSidecar() {
        CLOSE_EVENT_STREAM.countDown();
        CLIENT.shutdownNow();
        if (mockSidecar != null) mockSidecar.stop(0);
        if (mockNavidrome != null) mockNavidrome.stop(0);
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

    @Test
    void artistsRequiresSessionCookieWithoutCallingHub() throws Exception {
        int before = INTERNAL_SESSION_CALLS.get();
        mvc.perform(get("/api/nd/artists"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Hub-Handler", "Java :: MediaLibController.artists()"))
                .andExpect(jsonPath("$.detail").value("Требуется вход"));
        assertEquals(before, INTERNAL_SESSION_CALLS.get());
    }

    @Test
    void artistsRejectsExpiredHubSession() throws Exception {
        mvc.perform(get("/api/nd/artists").cookie(new Cookie("hm_session", "expired-session")))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Hub-Handler", "Java :: MediaLibController.artists()"))
                .andExpect(jsonPath("$.detail").value("Сессия истекла, войдите снова"));
    }

    @Test
    void artistsQueriesNavidromeDirectlyAndMapsContract() throws Exception {
        NAVIDROME_MODE.set("ok");
        mvc.perform(get("/api/nd/artists").cookie(new Cookie("hm_session", "valid-session")))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Server-Engine", "NoMute-Java-21"))
                .andExpect(header().string("X-Hub-Handler", "Java :: MediaLibController.artists()"))
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value("ar1"))
                .andExpect(jsonPath("$[0].name").value("Кино"))
                .andExpect(jsonPath("$[0].album_count").value(3))
                .andExpect(jsonPath("$[0].cover_url").value("/api/nd/cover/ar-1%202%2F3?size=300"))
                .andExpect(jsonPath("$[0].starred").value(true))
                .andExpect(jsonPath("$[1].id").value("ar2"))
                .andExpect(jsonPath("$[1].name").value("Кто-то"))
                .andExpect(jsonPath("$[1].album_count").value(0))
                .andExpect(jsonPath("$[1].cover_url").doesNotExist())
                .andExpect(jsonPath("$[1].starred").value(false));
    }

    @Test
    void artistsMapsNavidromeSubsonicErrorsAndOutages() throws Exception {
        try {
            NAVIDROME_MODE.set("error-50");
            mvc.perform(get("/api/nd/artists").cookie(new Cookie("hm_session", "valid-session")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("Нет прав на это в библиотеке"));

            NAVIDROME_MODE.set("down");
            mvc.perform(get("/api/nd/artists").cookie(new Cookie("hm_session", "valid-session")))
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.detail").value("Navidrome не отвечает"));
        } finally {
            NAVIDROME_MODE.set("ok");
        }
    }

    @Test
    void internalSessionPathRequiresKeyThroughJavaGateway() throws Exception {
        mvc.perform(get("/internal/session")).andExpect(status().isForbidden());
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    private static String hmacHex(String key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String md5Hex(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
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
