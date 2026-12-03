package ru.nomute.server;

import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies combined Stage B cutover: auth + favorites migrated from a single Hub SQLite database
 * and served entirely by Java without calling Python Hub.
 */
@SpringBootTest
@AutoConfigureMockMvc
class StageBCutoverTests {

    private static HttpServer nd;
    private static HttpServer unreachableHub;
    private static final AtomicInteger HUB_CALLS = new AtomicInteger();

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry r) throws Exception {
        unreachableHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        unreachableHub.createContext("/", ex -> {
            HUB_CALLS.incrementAndGet();
            byte[] err = "{\"detail\":\"Hub must not be called for migrated Stage B routes\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, err.length);
            ex.getResponseBody().write(err);
            ex.close();
        });
        unreachableHub.start();

        nd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nd.createContext("/rest/", ex -> {
            String ep = ex.getRequestURI().getPath().substring(ex.getRequestURI().getPath().lastIndexOf('/') + 1);
            String body = "getStarred2".equals(ep)
                    ? "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"starred2\":{\"song\":[{\"id\":\"s-mig\"}],\"album\":[],\"artist\":[]}}}"
                    : "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\"}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        nd.start();

        Path dir = Files.createTempDirectory("nomute-stage-b-cutover");
        Path hubDb = dir.resolve("hub.sqlite3");
        String fernetKey = AuthMigrationTests.key();
        String encryptedPw = new HubSecrets(fernetKey).encrypt("secretpw");
        String tokenHash = HubSecrets.hashToken("migrated-cookie");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + hubDb);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, nd_username VARCHAR(128) NOT NULL UNIQUE, nd_password_enc TEXT NOT NULL, is_admin BOOLEAN NOT NULL, created_at DATETIME NOT NULL, google_sub VARCHAR(255) UNIQUE, google_email VARCHAR(320), email VARCHAR(320) UNIQUE, last_seen_at DATETIME)");
            st.execute("CREATE UNIQUE INDEX uq_users_nd_username_nocase ON users(nd_username COLLATE NOCASE)");
            st.execute("CREATE TABLE sessions (id VARCHAR(64) PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL)");
            st.execute("CREATE TABLE invites (id INTEGER PRIMARY KEY, code VARCHAR(32) NOT NULL UNIQUE, note VARCHAR(128) NOT NULL, created_by INTEGER REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, used_at DATETIME, used_by INTEGER REFERENCES users(id))");
            st.execute("CREATE TABLE email_codes (id INTEGER PRIMARY KEY, email VARCHAR(320) NOT NULL, code_hash VARCHAR(64) NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL, used_at DATETIME)");
            st.execute("CREATE TABLE favorite_subjects (id INTEGER PRIMARY KEY, target_type TEXT, canonical_key TEXT, ref TEXT, nd_id TEXT, aliases TEXT, data TEXT, enriched_at TEXT)");
            st.execute("CREATE TABLE play_events (id INTEGER PRIMARY KEY, user_id INTEGER, event_id TEXT, ts TEXT, received_at TEXT, kind TEXT, target_type TEXT, ref TEXT, nd_song_id TEXT, nd_album_id TEXT, nd_artist_id TEXT, client TEXT, context TEXT, reverts_event_id TEXT, mirror_pending INTEGER, target_data TEXT)");
            st.execute("CREATE TABLE navidrome_sync (user_id INTEGER PRIMARY KEY, favorites_synced_at TEXT, favorites_bootstrapped_at TEXT)");

            st.execute("INSERT INTO users VALUES(11,'MigratedUser','" + encryptedPw + "',1,'2026-01-01 00:00:00',NULL,NULL,'mig@example.com',NULL)");
            st.execute("INSERT INTO sessions VALUES('" + tokenHash + "',11,'2026-01-01 00:00:00','2099-01-01 00:00:00')");
            st.execute("INSERT INTO favorite_subjects VALUES(1,'track','ref:dz:55','dz:55','s-mig','[\"ref:dz:55\",\"nd:s-mig\"]','{\"title\":\"Cutover Song\"}','2026-01-01 00:00:00')");
            st.execute("INSERT INTO play_events VALUES(1,11,'mig-ev-1','2026-01-02 00:00:00','2026-01-02 00:00:00','like','track','dz:55','s-mig',NULL,NULL,'pwa',NULL,NULL,0,'{\"title\":\"Cutover Song\"}')");
            st.execute("INSERT INTO navidrome_sync VALUES(11,'2026-01-02 00:00:00','2026-01-02 00:00:00')");
        }

        r.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + unreachableHub.getAddress().getPort());
        r.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + nd.getAddress().getPort());
        r.add("nomute.data-dir", () -> dir.resolve("java-data").toString());
        r.add("nomute.hub-db-path", hubDb::toString);
        r.add("nomute.hub-secret-key", () -> fernetKey);
        r.add("nomute.internal-secret", () -> "cutover-internal-key");
        r.add("nomute.local-auth-enabled", () -> true);
        r.add("nomute.local-favorites-enabled", () -> true);
    }

    @AfterAll
    static void stop() throws IOException {
        if (nd != null) nd.stop(0);
        if (unreachableHub != null) unreachableHub.stop(0);
    }

    @Autowired MockMvc mvc;

    @Test
    void migratedSessionAndFavoritesServeEndToEndWithoutHub() throws Exception {
        Cookie session = new Cookie("hm_session", "migrated-cookie");

        mvc.perform(get("/api/auth/me").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(11))
                .andExpect(jsonPath("$.username").value("MigratedUser"))
                .andExpect(jsonPath("$.is_admin").value(true));

        mvc.perform(get("/internal/session").cookie(session).header("X-NoMute-Internal-Key", "cutover-internal-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("MigratedUser"))
                .andExpect(jsonPath("$.password").value("secretpw"));

        mvc.perform(get("/api/starred").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.song_ids[0]").value("s-mig"))
                .andExpect(jsonPath("$.subjects[0].nd_id").value("s-mig"))
                .andExpect(jsonPath("$.subjects[0].liked").value(true));

        mvc.perform(post("/api/star").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"song_ids\":[\"s-new\"],\"event_id\":\"cutover-op-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mvc.perform(post("/api/auth/logout").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mvc.perform(get("/api/starred").cookie(session))
                .andExpect(status().isUnauthorized());

        assertEquals(0, HUB_CALLS.get());
    }
}
