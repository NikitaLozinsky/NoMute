package ru.nomute.server;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ServerApplicationTests {

    private static Path tempDataDir;
    private static Path tempStaticDir;
    private static HttpServer mockSidecar;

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
            byte[] resp = (ok ? "{\"ok\":true}" : "{\"detail\":\"bad\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.getResponseHeaders().set("X-Hub-Handler", "app.api.search.remember_search()");
            ex.sendResponseHeaders(ok ? 200 : 400, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        mockSidecar.start();
        int mockPort = mockSidecar.getAddress().getPort();

        registry.add("nomute.data-dir", () -> tempDataDir.toString());
        registry.add("nomute.static-dir", () -> tempStaticDir.toString());
        registry.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + mockPort);
        registry.add("nomute.navidrome-url", () -> "http://127.0.0.1:19998");
    }

    @AfterAll
    static void stopSidecar() {
        if (mockSidecar != null) mockSidecar.stop(0);
    }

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
        mvc.perform(post("/api/search/history")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"daft punk\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Hub-Handler", containsString("remember_search")))
                .andExpect(jsonPath("$.ok").value(true));
    }
}
