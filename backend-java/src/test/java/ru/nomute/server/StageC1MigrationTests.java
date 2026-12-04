package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import ru.nomute.server.security.HubSecrets;
import ru.nomute.server.service.EventBusService;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Stage C1 migrations: internal admin users, native Java SSE + internal publish,
 * native search history + hub DB migration, and local album/playlist track metadata resolution.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StageC1MigrationTests {

    private static final String INTERNAL_KEY = "c1-internal-secret";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer nd;
    private static HttpServer unreachableHub;
    private static final AtomicInteger HUB_CALLS = new AtomicInteger();

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry r) throws Exception {
        unreachableHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        unreachableHub.createContext("/", ex -> {
            HUB_CALLS.incrementAndGet();
            byte[] err = "{\"detail\":\"Hub must not be called in C1 cutover test\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, err.length);
            ex.getResponseBody().write(err);
            ex.close();
        });
        unreachableHub.start();

        nd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nd.createContext("/rest/", ex -> {
            String ep = ex.getRequestURI().getPath().substring(ex.getRequestURI().getPath().lastIndexOf('/') + 1);
            String body = switch (ep) {
                case "getAlbum" -> """
                        {"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                          "id":"al-1","name":"Discovery","artist":"Daft Punk","artistId":"ar-1","songCount":2,"duration":300,
                          "song":[
                            {"id":"nd-migrated-1","title":"One More Time","artist":"Daft Punk","duration":180},
                            {"id":"nd-live-2","title":"Aerodynamic","artist":"Daft Punk","duration":120}
                          ]
                        }}}""";
                case "getPlaylist" -> """
                        {"subsonic-response":{"status":"ok","version":"1.16.1","playlist":{
                          "id":"pl-1","name":"Mix","songCount":2,"duration":300,
                          "entry":[
                            {"id":"nd-migrated-1","title":"One More Time","artist":"Daft Punk","duration":180},
                            {"id":"nd-live-2","title":"Aerodynamic","artist":"Daft Punk","duration":120}
                          ]
                        }}}""";
                default -> "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\"}}";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        nd.start();

        Path dir = Files.createTempDirectory("nomute-c1-test");
        Path hubDb = dir.resolve("hub.sqlite3");
        String fernetKey = AuthMigrationTests.key();
        String encryptedPw = new HubSecrets(fernetKey).encrypt("secretpw");
        String token1 = HubSecrets.hashToken("c1-cookie-user1");
        String token2 = HubSecrets.hashToken("c1-cookie-user2");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + hubDb);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, nd_username VARCHAR(128) NOT NULL UNIQUE, nd_password_enc TEXT NOT NULL, is_admin BOOLEAN NOT NULL, created_at DATETIME NOT NULL, google_sub VARCHAR(255) UNIQUE, google_email VARCHAR(320), email VARCHAR(320) UNIQUE, last_seen_at DATETIME)");
            st.execute("CREATE UNIQUE INDEX uq_users_nd_username_nocase ON users(nd_username COLLATE NOCASE)");
            st.execute("CREATE TABLE sessions (id VARCHAR(64) PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL)");
            st.execute("CREATE TABLE invites (id INTEGER PRIMARY KEY, code VARCHAR(32) NOT NULL UNIQUE, note VARCHAR(128) NOT NULL, created_by INTEGER REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, used_at DATETIME, used_by INTEGER REFERENCES users(id))");
            st.execute("CREATE TABLE email_codes (id INTEGER PRIMARY KEY, email VARCHAR(320) NOT NULL, code_hash VARCHAR(64) NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL, used_at DATETIME)");
            st.execute("CREATE TABLE search_history (user_id INTEGER NOT NULL, query_key TEXT NOT NULL, query TEXT NOT NULL, searched_at TEXT NOT NULL, PRIMARY KEY (user_id, query_key))");
            st.execute("CREATE TABLE albums (id INTEGER PRIMARY KEY, deezer_album_id TEXT)");
            st.execute("CREATE TABLE tracks (id INTEGER PRIMARY KEY, album_id INTEGER, nd_song_id TEXT, deezer_track_id TEXT, explicit BOOLEAN)");

            st.execute("INSERT INTO users VALUES(1,'AdminUser','" + encryptedPw + "',1,'2026-01-01 00:00:00.000000','sub-1','admin@example.com','admin@example.com','2026-01-05 12:30:00.000000')");
            st.execute("INSERT INTO users VALUES(2,'MemberUser','" + encryptedPw + "',0,'2026-01-02 01:02:03.000000',NULL,NULL,NULL,NULL)");
            st.execute("INSERT INTO invites VALUES(1,'ABCD1234','Friend invite',1,'2026-01-01 00:00:00','2026-02-01 00:00:00','2026-01-02 01:02:03',2)");
            st.execute("INSERT INTO sessions VALUES('" + token1 + "',1,'2026-01-01 00:00:00','2099-01-01 00:00:00')");
            st.execute("INSERT INTO sessions VALUES('" + token2 + "',2,'2026-01-01 00:00:00','2099-01-01 00:00:00')");
            st.execute("INSERT INTO search_history VALUES(1,'daft punk','daft punk','2026-01-01 10:00:00.000000')");
            st.execute("INSERT INTO search_history VALUES(2,'other user','other user','2026-01-01 11:00:00.000000')");
            st.execute("INSERT INTO albums VALUES(10,'302127')");
            st.execute("INSERT INTO tracks VALUES(101,10,'nd-migrated-1','3135556',1)");
        }

        r.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + unreachableHub.getAddress().getPort());
        r.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + nd.getAddress().getPort());
        r.add("nomute.data-dir", () -> dir.resolve("java-data").toString());
        r.add("nomute.hub-db-path", hubDb::toString);
        r.add("nomute.hub-secret-key", () -> fernetKey);
        r.add("nomute.internal-secret", () -> INTERNAL_KEY);
        r.add("nomute.local-auth-enabled", () -> true);
        r.add("nomute.local-favorites-enabled", () -> true);
        r.add("nomute.local-events-enabled", () -> true);
        r.add("nomute.local-search-history-enabled", () -> true);
    }

    @AfterAll
    static void stop() throws IOException {
        if (nd != null) nd.stop(0);
        if (unreachableHub != null) unreachableHub.stop(0);
    }

    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired EventBusService eventBus;

    @Test
    @Order(1)
    void internalAdminUsersAndTrackMetadataWorkWithoutHub() throws Exception {
        HUB_CALLS.set(0);

        mvc.perform(get("/internal/admin/users")).andExpect(status().isForbidden());
        mvc.perform(get("/internal/admin/users/1")).andExpect(status().isForbidden());

        String listJson = mvc.perform(get("/internal/admin/users")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].username").value("AdminUser"))
                .andExpect(jsonPath("$[0].is_admin").value(true))
                .andExpect(jsonPath("$[0].google_email").value("admin@example.com"))
                .andExpect(jsonPath("$[1].username").value("MemberUser"))
                .andExpect(jsonPath("$[1].invite_note").value("Friend invite"))
                .andReturn().getResponse().getContentAsString();
        JsonNode users = JSON.readTree(listJson);
        assertEquals("2026-01-01T00:00:00.000000", users.get(0).path("created_at").asText());
        assertEquals("2026-01-05T12:30:00.000000", users.get(0).path("last_seen_at").asText());

        mvc.perform(get("/internal/admin/users/2")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(2))
                .andExpect(jsonPath("$.invite_note").value("Friend invite"));

        mvc.perform(get("/internal/admin/users/999")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Нет такого пользователя"));

        // Live track-link with explicit & deezer_track_id
        mvc.perform(post("/internal/favorites/track-link")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"dz:3135557\",\"nd_song_id\":\"nd-live-2\",\"deezer_track_id\":\"3135557\",\"explicit\":false,\"track_id\":102}"))
                .andExpect(status().isOk());

        Cookie session1 = new Cookie("hm_session", "c1-cookie-user1");
        mvc.perform(get("/api/nd/albums/al-1").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tracks[0].ref").value("dz:3135556"))
                .andExpect(jsonPath("$.tracks[0].library_track_id").value(101))
                .andExpect(jsonPath("$.tracks[0].explicit").value(true))
                .andExpect(jsonPath("$.tracks[1].ref").value("dz:3135557"))
                .andExpect(jsonPath("$.tracks[1].library_track_id").value(102))
                .andExpect(jsonPath("$.tracks[1].explicit").value(false));

        mvc.perform(get("/api/playlists/pl-1").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tracks[0].ref").value("dz:3135556"))
                .andExpect(jsonPath("$.tracks[1].ref").value("dz:3135557"));

        assertEquals(0, HUB_CALLS.get());
    }

    @Test
    @Order(2)
    void searchHistoryMigratesDeduplicatesPrunesAndGuardsProxy() throws Exception {
        HUB_CALLS.set(0);
        Cookie session1 = new Cookie("hm_session", "c1-cookie-user1");
        Cookie session2 = new Cookie("hm_session", "c1-cookie-user2");

        mvc.perform(get("/api/search/history")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/search/history").cookie(session1)).andExpect(status().isMethodNotAllowed());

        // Migrated row present initially
        mvc.perform(get("/api/search/history").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.queries[0]").value("daft punk"));

        // Validation parity
        mvc.perform(post("/api/search/history").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\" a \"}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/search/history").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableEntity());

        // Insert 30 new queries -> total 31 triggers LRU prune down to 30, plus casefold update on Daft Punk
        for (int i = 1; i <= 30; i++) {
            mvc.perform(post("/api/search/history").cookie(session1)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"track " + i + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));
        }
        String res = mvc.perform(get("/api/search/history").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.queries.length()").value(30))
                .andReturn().getResponse().getContentAsString();
        JsonNode queries = JSON.readTree(res).path("queries");
        assertEquals("track 30", queries.get(0).asText());
        assertFalse(res.contains("\"daft punk\""));

        mvc.perform(post("/api/search/history").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"Justice\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/search/history").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"  justice  \"}"))
                .andExpect(status().isOk());

        String afterCase = mvc.perform(get("/api/search/history").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.queries[0]").value("justice"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(afterCase.contains("\"Justice\""));

        // Clear affects only user 1, leaves user 2 intact
        mvc.perform(delete("/api/search/history").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(get("/api/search/history").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.queries.length()").value(0));
        mvc.perform(get("/api/search/history").cookie(session2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.queries[0]").value("other user"));

        assertEquals(0, HUB_CALLS.get());
    }

    @Test
    @Order(3)
    void nativeSseStreamsPingInternalEventsStarAndSearchHistory() throws Exception {
        HUB_CALLS.set(0);
        mvc.perform(get("/api/events")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/events").cookie(new Cookie("hm_session", "c1-cookie-user1")))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/internal/events/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":1,\"event\":\"download\",\"data\":{\"id\":7}}"))
                .andExpect(status().isForbidden());

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/events"))
                .header("Cookie", "hm_session=c1-cookie-user1")
                .GET()
                .build();
        HttpResponse<java.io.InputStream> streamResp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, streamResp.statusCode());
        assertEquals("no-cache", streamResp.headers().firstValue("Cache-Control").orElse(""));
        assertEquals("no", streamResp.headers().firstValue("X-Accel-Buffering").orElse(""));

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(streamResp.body(), StandardCharsets.UTF_8))) {
            List<String> firstEvent = readSseFrame(reader);
            assertTrue(firstEvent.contains("event:ping"));
            assertTrue(firstEvent.contains("data:{}"));

            // Internal publish for user 2 should NOT reach user 1, only event for user 1
            mvc.perform(post("/internal/events/publish")
                            .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"user_id\":2,\"event\":\"download\",\"data\":{\"batch_id\":999}}"))
                    .andExpect(status().isOk());
            mvc.perform(post("/internal/events/publish")
                            .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"user_id\":1,\"event\":\"download\",\"data\":{\"batch_id\":42}}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));

            List<String> downloadEvent = readSseFrame(reader);
            assertTrue(downloadEvent.contains("event:download"));
            assertTrue(downloadEvent.stream().anyMatch(l -> l.equals("data:{\"batch_id\":42}")));

            // Star triggers "library" event
            Cookie session1 = new Cookie("hm_session", "c1-cookie-user1");
            mvc.perform(post("/api/star").cookie(session1)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"song_ids\":[\"nd-migrated-1\"],\"client\":\"pwa\"}"))
                    .andExpect(status().isOk());
            List<String> libEvent = readSseFrame(reader);
            assertTrue(libEvent.contains("event:library"));
            assertTrue(libEvent.stream().anyMatch(l -> l.equals("data:{\"kind\":\"starred\"}")));

            // Search history triggers "search_history" event
            mvc.perform(post("/api/search/history").cookie(session1)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"Kavinsky\"}"))
                    .andExpect(status().isOk());
            List<String> searchEvent = readSseFrame(reader);
            assertTrue(searchEvent.contains("event:search_history"));
            assertTrue(searchEvent.contains("data:{}"));
        } finally {
            streamResp.body().close();
        }
        assertEquals(0, HUB_CALLS.get());
    }

    private static List<String> readSseFrame(BufferedReader reader) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (!lines.isEmpty()) return lines;
            } else {
                lines.add(line);
            }
        }
        throw new IllegalStateException("SSE stream ended before complete frame: " + lines);
    }
}
