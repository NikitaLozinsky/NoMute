package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import ru.nomute.server.security.HubSecrets;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class InternalFavoritesTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INTERNAL_KEY = "b3-internal-key";
    private static HttpServer nd;
    private static HttpServer hub;
    private static final AtomicInteger LEGACY_INPUT_CALLS = new AtomicInteger();
    private static final AtomicInteger LEGACY_CTX_CALLS = new AtomicInteger();

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry r) throws Exception {
        hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/internal/playlist-input/create", ex -> {
            LEGACY_INPUT_CALLS.incrementAndGet();
            reply(ex, 500, "{\"detail\":\"must not call python create\"}");
        });
        hub.createContext("/internal/playlist-input/add", ex -> {
            LEGACY_INPUT_CALLS.incrementAndGet();
            reply(ex, 500, "{\"detail\":\"must not call python add\"}");
        });
        hub.createContext("/internal/playlist-input/remove", ex -> {
            LEGACY_INPUT_CALLS.incrementAndGet();
            reply(ex, 500, "{\"detail\":\"must not call python remove\"}");
        });
        hub.createContext("/internal/library-context", ex -> {
            LEGACY_CTX_CALLS.incrementAndGet();
            reply(ex, 500, "{\"detail\":\"local liked must survive hub failure\"}");
        });
        hub.start();

        nd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nd.createContext("/rest/", ex -> {
            String ep = ex.getRequestURI().getPath().substring(ex.getRequestURI().getPath().lastIndexOf('/') + 1);
            String body = switch (ep) {
                case "getStarred2" -> "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"starred2\":{\"song\":[{\"id\":\"nd-s1\",\"title\":\"Local Song\",\"artist\":\"Artist\",\"starred\":\"2026-10-20T10:00:00Z\"}],\"album\":[],\"artist\":[]}}}";
                case "createPlaylist" -> "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"playlist\":{\"id\":\"pl-9\",\"name\":\"My List\",\"songCount\":0,\"duration\":0}}}";
                default -> "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\"}}";
            };
            reply(ex, 200, body);
        });
        nd.start();

        Path dir = Files.createTempDirectory("nomute-internal-fav-test");
        r.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + hub.getAddress().getPort());
        r.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + nd.getAddress().getPort());
        r.add("nomute.data-dir", () -> dir.toString());
        r.add("nomute.hub-secret-key", AuthMigrationTests::key);
        r.add("nomute.internal-secret", () -> INTERNAL_KEY);
        r.add("nomute.local-auth-enabled", () -> true);
        r.add("nomute.local-favorites-enabled", () -> true);
    }

    @AfterAll
    static void stop() {
        if (nd != null) nd.stop(0);
        if (hub != null) hub.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    void internalFavoritesApiAndLocalPlaylistAndLikedCutoverWorkWithoutHub() throws Exception {
        String key = AuthMigrationTests.key();
        String enc = new HubSecrets(key).encrypt("pw");
        String tok = "b3-session";
        jdbc.update("INSERT OR IGNORE INTO users(id,nd_username,nd_password_enc,is_admin,created_at) VALUES(21,'b3user',?,0,'2026-01-01 00:00:00')", enc);
        jdbc.update("INSERT OR IGNORE INTO sessions(id,user_id,created_at,expires_at) VALUES(?,21,'2026-01-01 00:00:00','2099-01-01 00:00:00')",
                HubSecrets.hashToken(tok));

        // 1. Key required
        mvc.perform(get("/internal/favorites/snapshot?user_id=21")).andExpect(status().isForbidden());
        mvc.perform(post("/internal/favorites/remember").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());

        // 2. track-link + remember + record + snapshot + clear-pending
        mvc.perform(post("/internal/favorites/track-link")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"dz:42\",\"nd_song_id\":\"nd-s1\",\"deezer_album_id\":\"420\",\"track_id\":501}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));

        mvc.perform(post("/internal/favorites/import-provenance")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":21,\"target_type\":\"track\",\"target_key\":\"ref:dz:99\",\"ref\":\"dz:99\",\"pending_like\":true}"))
                .andExpect(status().isOk());

        mvc.perform(post("/internal/favorites/remember")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":{\"target_type\":\"track\",\"ref\":\"dz:42\",\"target_data\":{\"title\":\"Local Song\"}},\"extra_aliases\":[\"nd:old-s1\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canonical_key").value("nd:old-s1"));

        mvc.perform(post("/internal/favorites/command")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":21,\"targets\":[{\"target_type\":\"track\",\"ref\":\"dz:42\"}],\"liked\":true,\"operation\":\"b3-op-1\",\"client\":\"assistant\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.event_ids.length()").value(1));

        String snap = mvc.perform(get("/internal/favorites/snapshot?user_id=21")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        JsonNode snapArr = JSON.readTree(snap);
        assertEquals(1, snapArr.size());
        assertTrue(snapArr.get(0).path("liked").asBoolean());
        assertEquals("nd-s1", snapArr.get(0).path("nd_id").asText());

        // 3. /api/nd/liked works completely locally without calling Python /internal/library-context
        Cookie session = new Cookie("hm_session", tok);
        mvc.perform(get("/api/nd/liked").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.songs[0].nd_song_id").value("nd-s1"))
                .andExpect(jsonPath("$.songs[1].ref").value("dz:99"));
        assertEquals(0, LEGACY_CTX_CALLS.get());

        // clear-pending removes dz:99
        mvc.perform(post("/internal/favorites/clear-pending")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":21,\"ref\":\"dz:99\"}"))
                .andExpect(status().isOk());

        // 4. reconcile via internal endpoint
        mvc.perform(post("/internal/favorites/reconcile")
                        .header("X-NoMute-Internal-Key", INTERNAL_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user_id\":21,\"starred2\":{\"song\":[{\"id\":\"nd-s2\",\"starred\":\"2026-10-20T00:00:00Z\"}],\"album\":[],\"artist\":[]},\"now\":\"2026-10-26T12:00:00\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(1));

        // 5. Playlist create & remove validate in Java without calling Python /internal/playlist-input/*
        mvc.perform(post("/api/playlists").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"My List\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("pl-9"));
        mvc.perform(post("/api/playlists").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/playlists").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":123}"))
                .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/playlists/pl-9/remove").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"indexes\":[2,0,2]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(post("/api/playlists/pl-9/remove").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"indexes\":[]}"))
                .andExpect(status().isUnprocessableEntity());

        // Playlist add resolves library_track_ids locally without calling Python /internal/playlist-input/add
        mvc.perform(post("/api/playlists/pl-9/add").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"song_ids\":[\"extra-1\"],\"library_track_ids\":[501,999,501]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.added").value(3));
        mvc.perform(post("/api/playlists/pl-9/add").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"library_track_ids\":[999]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/playlists/pl-9/add").cookie(session).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"library_track_ids\":[\"bad\"]}"))
                .andExpect(status().isUnprocessableEntity());

        assertEquals(0, LEGACY_INPUT_CALLS.get());
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
