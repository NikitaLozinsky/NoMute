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
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import ru.nomute.server.security.HubSecrets;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Stage C2: full removal of /internal/library-context in cutover mode via local
 * catalog cache migration/sync, and local Dislikes CRUD + migration + Hub audit hook.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StageC2MigrationTests {

    private static final String INTERNAL_KEY = "c2-internal-secret";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer nd;
    private static HttpServer hub;
    private static final AtomicInteger LIBRARY_CTX_CALLS = new AtomicInteger();
    private static final List<JsonNode> AUDIT_EVENTS = new CopyOnWriteArrayList<>();
    private static final List<String> AUDIT_COOKIES = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry r) throws Exception {
        hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/internal/library-context", ex -> {
            LIBRARY_CTX_CALLS.incrementAndGet();
            reply(ex, 500, "{\"detail\":\"/internal/library-context must NOT be called\"}");
        });
        hub.createContext("/internal/plays/dislike-event", ex -> {
            assertEquals(INTERNAL_KEY, ex.getRequestHeaders().getFirst("X-NoMute-Internal-Key"));
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            if (cookie != null) AUDIT_COOKIES.add(cookie);
            byte[] body = ex.getRequestBody().readAllBytes();
            AUDIT_EVENTS.add(JSON.readTree(body));
            reply(ex, 200, "{\"ok\":true}");
        });
        hub.start();

        nd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nd.createContext("/rest/", ex -> {
            String ep = ex.getRequestURI().getPath().substring(ex.getRequestURI().getPath().lastIndexOf('/') + 1);
            String body = "getStarred2".equals(ep)
                    ? "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"starred2\":{\"song\":[],\"album\":[],\"artist\":[]}}}"
                    : "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\"}}";
            reply(ex, 200, body);
        });
        nd.start();

        Path dir = Files.createTempDirectory("nomute-c2-test");
        Path hubDb = dir.resolve("hub.sqlite3");
        String fernetKey = AuthMigrationTests.key();
        String encryptedPw = new HubSecrets(fernetKey).encrypt("secretpw");
        String token1 = HubSecrets.hashToken("c2-cookie-1");
        String token2 = HubSecrets.hashToken("c2-cookie-2");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + hubDb);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, nd_username VARCHAR(128) NOT NULL UNIQUE, nd_password_enc TEXT NOT NULL, is_admin BOOLEAN NOT NULL, created_at DATETIME NOT NULL, google_sub VARCHAR(255) UNIQUE, google_email VARCHAR(320), email VARCHAR(320) UNIQUE, last_seen_at DATETIME)");
            st.execute("CREATE UNIQUE INDEX uq_users_nd_username_nocase ON users(nd_username COLLATE NOCASE)");
            st.execute("CREATE TABLE sessions (id VARCHAR(64) PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL)");
            st.execute("CREATE TABLE invites (id INTEGER PRIMARY KEY, code VARCHAR(32) NOT NULL UNIQUE, note VARCHAR(128) NOT NULL, created_by INTEGER REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, used_at DATETIME, used_by INTEGER REFERENCES users(id))");
            st.execute("CREATE TABLE email_codes (id INTEGER PRIMARY KEY, email VARCHAR(320) NOT NULL, code_hash VARCHAR(64) NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL, used_at DATETIME)");
            st.execute("CREATE TABLE catalog_cache (key TEXT PRIMARY KEY, payload_json TEXT NOT NULL, fetched_at TEXT NOT NULL, ttl_s INTEGER NOT NULL)");
            st.execute("CREATE TABLE favorite_subjects (id INTEGER PRIMARY KEY, target_type TEXT, canonical_key TEXT, ref TEXT, nd_id TEXT, aliases TEXT, data TEXT, enriched_at TEXT)");
            st.execute("CREATE TABLE play_events (id INTEGER PRIMARY KEY, user_id INTEGER, event_id TEXT, ts TEXT, received_at TEXT, kind TEXT, target_type TEXT, ref TEXT, nd_song_id TEXT, nd_album_id TEXT, nd_artist_id TEXT, client TEXT, context TEXT, reverts_event_id TEXT, mirror_pending INTEGER, target_data TEXT)");
            st.execute("CREATE TABLE dislikes (id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL, ref TEXT, nd_song_id TEXT, artist_ref TEXT, artist TEXT, title TEXT, source TEXT NOT NULL, created_at TEXT NOT NULL)");

            st.execute("INSERT INTO users VALUES(1,'UserOne','" + encryptedPw + "',1,'2026-01-01 00:00:00',NULL,NULL,NULL,NULL)");
            st.execute("INSERT INTO users VALUES(2,'UserTwo','" + encryptedPw + "',0,'2026-01-01 00:00:00',NULL,NULL,NULL,NULL)");
            st.execute("INSERT INTO sessions VALUES('" + token1 + "',1,'2026-01-01 00:00:00','2099-01-01 00:00:00')");
            st.execute("INSERT INTO sessions VALUES('" + token2 + "',2,'2026-01-01 00:00:00','2099-01-01 00:00:00')");
            st.execute("INSERT INTO catalog_cache VALUES('dz:track:500','{\"v\":{\"title\":\"Cached Song\",\"artist\":\"Cached Artist\",\"duration_s\":215}}','2026-01-01 00:00:00',86400)");
            st.execute("INSERT INTO catalog_cache VALUES('ignored:key:1','{\"v\":{\"title\":\"Ignored\"}}','2026-01-01 00:00:00',86400)");
            st.execute("INSERT INTO favorite_subjects VALUES(1,'track','ref:dz:500','dz:500',NULL,'[\"ref:dz:500\"]','{}','2026-01-01 00:00:00')");
            st.execute("INSERT INTO play_events VALUES(1,1,'c2-like-1','2026-01-02 00:00:00','2026-01-02 00:00:00','like','track','dz:500',NULL,NULL,NULL,'pwa',NULL,NULL,0,'{}')");
            st.execute("INSERT INTO dislikes VALUES(7,1,'dz:777',NULL,NULL,'Old Artist','Old Title','pwa','2026-01-03 10:00:00.000000')");
            st.execute("INSERT INTO dislikes VALUES(8,2,'dz:888',NULL,NULL,'Two Artist','Two Title','app','2026-01-04 10:00:00.000000')");
        }

        r.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + hub.getAddress().getPort());
        r.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + nd.getAddress().getPort());
        r.add("nomute.data-dir", () -> dir.resolve("java-data").toString());
        r.add("nomute.hub-db-path", hubDb::toString);
        r.add("nomute.hub-secret-key", () -> fernetKey);
        r.add("nomute.internal-secret", () -> INTERNAL_KEY);
        r.add("nomute.local-auth-enabled", () -> true);
        r.add("nomute.local-favorites-enabled", () -> true);
        r.add("nomute.local-dislikes-enabled", () -> true);
    }

    @AfterAll
    static void stop() {
        if (nd != null) nd.stop(0);
        if (hub != null) hub.stop(0);
    }

    @Autowired MockMvc mvc;

    @Test
    @Order(1)
    void localLikedUsesMigratedAndSyncedCatalogCacheWithoutLibraryContextCalls() throws Exception {
        LIBRARY_CTX_CALLS.set(0);
        Cookie session1 = new Cookie("hm_session", "c2-cookie-1");

        // Migrated dz:track:500 resolves title/artist for pending like without calling Python
        mvc.perform(get("/api/nd/liked").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.songs[0].ref").value("dz:500"))
                .andExpect(jsonPath("$.songs[0].title").value("Cached Song"))
                .andExpect(jsonPath("$.songs[0].artist").value("Cached Artist"));

        // Internal catalog-cache sync works & protects internal key
        mvc.perform(post("/internal/favorites/catalog-cache")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"entries\":{}}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/favorites/catalog-cache")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"entries\":{\"mix:track:dz:501\":{\"title\":\"Synced Mix Title\",\"artist\":\"Sync Artist\",\"duration_s\":190}}}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));

        mvc.perform(post("/internal/favorites/import-provenance")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":1,\"target_type\":\"track\",\"target_key\":\"ref:dz:501\",\"ref\":\"dz:501\",\"pending_like\":true}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/nd/liked").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.songs[1].ref").value("dz:501"))
                .andExpect(jsonPath("$.songs[1].title").value("Synced Mix Title"));

        assertEquals(0, LIBRARY_CTX_CALLS.get());
    }

    @Test
    @Order(2)
    void publicDislikesMigrateValidateDeduplicateRemoveAndForwardAuditEvents() throws Exception {
        AUDIT_EVENTS.clear();
        AUDIT_COOKIES.clear();
        Cookie session1 = new Cookie("hm_session", "c2-cookie-1");

        mvc.perform(get("/api/dislikes")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/dislikes").cookie(session1)).andExpect(status().isMethodNotAllowed());
        mvc.perform(get("/api/dislikes/7").cookie(session1)).andExpect(status().isMethodNotAllowed());

        // Migrated dislike
        mvc.perform(get("/api/dislikes").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(7))
                .andExpect(jsonPath("$[0].ref").value("dz:777"))
                .andExpect(jsonPath("$[0].created_at").value("2026-01-03T10:00:00.000000"));

        // Validation parity: empty or mixed track+artist -> 422
        mvc.perform(post("/api/dislikes").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ref\":\"dz:1\",\"artist_ref\":\"dz:ar1\"}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/dislikes").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"artist\":\"Nobody\"}"))
                .andExpect(status().isUnprocessableEntity());

        // Track-link lets add/remove complete ref <-> nd_song_id
        mvc.perform(post("/internal/favorites/track-link")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"dz:901\",\"nd_song_id\":\"nd-901\"}"))
                .andExpect(status().isOk());

        // Add dislike by ref from Android app -> source='app', fills nd_song_id, emits audit event
        String addedJson = mvc.perform(post("/api/dislikes").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"dz:901\",\"artist\":\"Daft\",\"title\":\"Robot\",\"client\":\"app-android\",\"context\":\"wave:w1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ref").value("dz:901"))
                .andExpect(jsonPath("$.nd_song_id").value("nd-901"))
                .andExpect(jsonPath("$.source").value("app"))
                .andReturn().getResponse().getContentAsString();
        long createdId = JSON.readTree(addedJson).path("id").asLong();

        assertEquals(1, AUDIT_EVENTS.size());
        assertEquals(1, AUDIT_COOKIES.size());
        assertEquals("hm_session=c2-cookie-1", AUDIT_COOKIES.get(0));
        assertEquals("dislike", AUDIT_EVENTS.get(0).path("kind").asText());
        assertEquals("track", AUDIT_EVENTS.get(0).path("target_type").asText());
        assertEquals("wave:w1", AUDIT_EVENTS.get(0).path("context").asText());

        // Re-adding same song by nd_song_id returns the same row ID without duplication
        mvc.perform(post("/api/dislikes").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nd_song_id\":\"nd-901\",\"client\":\"pwa\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(createdId));
        mvc.perform(get("/api/dislikes").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // Add artist dislike
        String artistAdded = mvc.perform(post("/api/dislikes").cookie(session1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"artist_ref\":\"dz:ar27\",\"artist\":\"Artist X\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.artist_ref").value("dz:ar27"))
                .andExpect(jsonPath("$.source").value("pwa"))
                .andReturn().getResponse().getContentAsString();
        long artistId = JSON.readTree(artistAdded).path("id").asLong();

        // DELETE /api/dislikes without params -> 400
        mvc.perform(delete("/api/dislikes").cookie(session1))
                .andExpect(status().isBadRequest());

        // DELETE /api/dislikes by nd_song_id removes dz:901 row and forwards undislike
        mvc.perform(delete("/api/dislikes?nd_song_id=nd-901&client=app").cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed").value(1));
        assertTrue(AUDIT_EVENTS.stream().anyMatch(ev -> "undislike".equals(ev.path("kind").asText())));

        // User 1 cannot delete User 2's dislike (id=8) -> 404
        mvc.perform(delete("/api/dislikes/8").cookie(session1))
                .andExpect(status().isNotFound());

        // Delete artist dislike by id
        mvc.perform(delete("/api/dislikes/" + artistId).cookie(session1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed").value(1));
    }

    @Test
    @Order(3)
    void internalDislikesApiSupportsFilterNullNoTargetAddAndDelete() throws Exception {
        mvc.perform(get("/internal/dislikes?user_id=1")).andExpect(status().isForbidden());

        // before filter excludes 2026-01-03 row if before=2026-01-02
        mvc.perform(get("/internal/dislikes?user_id=1&before=2026-01-02T00:00:00")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.length()").value(0));

        mvc.perform(get("/internal/dislikes?user_id=2")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(8));

        // Add with no target -> JSON null
        mvc.perform(post("/internal/dislikes/add")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":2,\"source\":\"pwa\",\"complete\":false}"))
                .andExpect(status().isOk())
                .andExpect(content().string("null"));

        mvc.perform(post("/internal/dislikes/add")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":2,\"ref\":\"hm:44\",\"artist\":\"HmArt\",\"source\":\"yandex_import\",\"complete\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ref").value("hm:44"));

        mvc.perform(post("/internal/dislikes/remove")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":2,\"ref\":\"hm:44\",\"complete\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed").value(1));

        mvc.perform(delete("/internal/dislikes/8?user_id=1")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/internal/dislikes/8?user_id=2")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed").value(1));
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
