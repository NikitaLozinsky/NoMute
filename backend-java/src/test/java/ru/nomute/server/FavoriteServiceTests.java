package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import ru.nomute.server.service.FavoriteService;
import ru.nomute.server.service.FavoriteStoreService;
import ru.nomute.server.service.HubSessionService.UserCredentials;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class FavoriteServiceTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Cookie SESSION = new Cookie("hm_session", "fav-session-token");

    private static HttpServer hub;
    private static HttpServer nd;
    private static final AtomicInteger PROXY_CALLS = new AtomicInteger();
    private static final List<Map<String, List<String>>> ND_CALLS = new CopyOnWriteArrayList<>();
    private static final AtomicReference<String> STARRED_BODY = new AtomicReference<>("""
            {"song":[{"id":"s1","starred":"2026-10-20T10:00:00Z"}],"album":[{"id":"a1"}],"artist":[{"id":"ar1"}]}
            """);
    private static final AtomicReference<String> SONG_ALBUM_ID = new AtomicReference<>("nd-alb-99");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/internal/session", ex -> {
            String key = ex.getRequestHeaders().getFirst("X-NoMute-Internal-Key");
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            if (key == null || key.isBlank() || cookie == null || !cookie.contains("fav-session-token")) {
                reply(ex, 401, "{\"detail\":\"Требуется вход\"}");
                return;
            }
            reply(ex, 200, "{\"id\":7,\"username\":\"qa\",\"password\":\"qapw\",\"is_admin\":false}");
        });
        hub.createContext("/", ex -> {
            PROXY_CALLS.incrementAndGet();
            reply(ex, 500, "{\"detail\":\"should not reach python proxy\"}");
        });
        hub.start();

        nd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nd.createContext("/rest/", ex -> {
            String ep = ex.getRequestURI().getPath().substring(ex.getRequestURI().getPath().lastIndexOf('/') + 1);
            Map<String, List<String>> params = parseParams(ex);
            ND_CALLS.add(Map.of("ep", List.of(ep)));
            ND_CALLS.add(params);
            if ("getStarred2".equals(ep)) {
                reply(ex, 200, "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"starred2\":"
                        + STARRED_BODY.get() + "}}");
                return;
            }
            if ("getSong".equals(ep)) {
                String alb = SONG_ALBUM_ID.get();
                String albumField = alb == null ? "" : ",\"albumId\":\"" + alb + "\"";
                reply(ex, 200, "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"song\":{\"id\":\"s-cat\",\"artist\":\"Артист\"" + albumField + "}}}");
                return;
            }
            if ("search3".equals(ep)) {
                List<String> q = params.getOrDefault("query", List.of());
                String query = q.isEmpty() ? "" : q.getFirst();
                String artists = "Unique Artist".equals(query)
                        ? "[{\"id\":\"nd-art-1\",\"name\":\"Unique Artist\"}]"
                        : "[{\"id\":\"a1\",\"name\":\"Dup\"},{\"id\":\"a2\",\"name\":\"Dup\"}]";
                reply(ex, 200, "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\",\"searchResult3\":{\"artist\":" + artists + "}}}");
                return;
            }
            reply(ex, 200, "{\"subsonic-response\":{\"status\":\"ok\",\"version\":\"1.16.1\"}}");
        });
        nd.start();

        Path dir = Files.createTempDirectory("nomute-fav-test");
        r.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + hub.getAddress().getPort());
        r.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + nd.getAddress().getPort());
        r.add("nomute.data-dir", () -> dir.toString());
        r.add("nomute.internal-secret", () -> "fav-test-internal-secret");
        r.add("nomute.local-favorites-enabled", () -> true);
    }

    @AfterAll
    static void stop() {
        if (hub != null) hub.stop(0);
        if (nd != null) nd.stop(0);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired FavoriteStoreService store;
    @Autowired FavoriteService favorites;

    @BeforeEach
    void reset() {
        PROXY_CALLS.set(0);
        ND_CALLS.clear();
        STARRED_BODY.set("""
                {"song":[{"id":"s1","starred":"2026-10-20T10:00:00Z"}],"album":[{"id":"a1"}],"artist":[{"id":"ar1"}]}
                """);
        SONG_ALBUM_ID.set("nd-alb-99");
        jdbc.execute("DELETE FROM favorite_events");
        jdbc.execute("DELETE FROM favorite_subjects");
        jdbc.execute("DELETE FROM favorite_sync");
        jdbc.execute("DELETE FROM favorite_track_links");
        jdbc.execute("DELETE FROM favorite_import_provenance");
    }

    @Test
    void starredAndStarRequireSessionAndNeverHitPythonProxy() throws Exception {
        mvc.perform(get("/api/starred")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/star").contentType(MediaType.APPLICATION_JSON).content("{\"song_ids\":[\"s1\"]}"))
                .andExpect(status().isUnauthorized());
        assertEquals(0, PROXY_CALLS.get());
    }

    @Test
    void starCommandIdempotencyChunksDelayedAndPendingRefClear() throws Exception {
        String body = """
                {
                  "song_ids": ["s1"],
                  "album_ids": ["a1"],
                  "artist_ids": ["ar1"],
                  "event_id": "op-1",
                  "ts": "2026-10-26T12:00:00Z",
                  "client": "pwa"
                }
                """;
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.event_ids.length()").value(3));

        assertEquals(0, PROXY_CALLS.get());
        assertEquals(3, countEndpoint("star"));

        // Retry with the exact same operation id must be idempotent (no duplicate Navidrome calls).
        ND_CALLS.clear();
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.event_ids.length()").value(3));
        assertEquals(0, countEndpoint("star"));

        // Delayed older unstar must not touch Navidrome live mirror.
        String older = """
                {
                  "song_ids": ["s1"],
                  "unstar": true,
                  "event_id": "op-old",
                  "ts": "2026-10-25T10:00:00Z"
                }
                """;
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON).content(older))
                .andExpect(status().isOk());
        assertEquals(0, countEndpoint("unstar"));

        // GET /api/starred still reports s1 liked from own journal.
        var starredRes = mvc.perform(get("/api/starred").cookie(SESSION))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.song_ids[0]").value("s1"))
                .andReturn().getResponse().getContentAsString();
        JsonNode starredJson = JSON.readTree(starredRes);
        assertEquals(true, findSubjectByNdId(starredJson.path("subjects"), "s1").path("liked").asBoolean(), starredRes);
    }

    @Test
    void bulkStarChunksBy200AndCatalogAlbumRefAndPendingRefs() throws Exception {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 405; i++) many.add("song-" + i);
        String bulk = JSON.writeValueAsString(Map.of("song_ids", many, "event_id", "bulk-1"));
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON).content(bulk))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.event_ids.length()").value(405));
        assertEquals(3, countEndpoint("star"));

        // Starring pending catalog refs directly is rejected with 400.
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refs\":[\"dz:777\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Чтобы отметить трек каталога, поставьте его в загрузку с ♥"));

        // Unstarring pending ref clears import pending flag.
        store.recordImportProvenance(7L, "track", "ref:dz:777", "dz:777", true);
        mvc.perform(get("/api/starred").cookie(SESSION))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refs[0]").value("dz:777"));

        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refs\":[\"dz:777\"],\"unstar\":true,\"event_id\":\"unlike-ref-1\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/starred").cookie(SESSION))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refs").isEmpty());

        // catalog_album_ref resolution errors and success.
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"catalog_album_ref\":\"dz:900\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Этого альбома ещё нет в библиотеке — сначала скачайте его"));

        store.upsertTrackLink("dz:901", "s-cat", "900");
        SONG_ALBUM_ID.set(null);
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"catalog_album_ref\":\"dz:900\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Альбом ещё не появился в Navidrome"));

        SONG_ALBUM_ID.set("nd-alb-99");
        ND_CALLS.clear();
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"catalog_album_ref\":\"dz:900\",\"event_id\":\"cat-alb-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.event_ids.length()").value(1));
        assertEquals(1, countEndpoint("star"));
    }

    @Test
    void validationRejectsMalformedPayloadsWith422() throws Exception {
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":[{\"target_type\":\"album\",\"nd_song_id\":\"s1\"}]}"))
                .andExpect(status().isUnprocessableEntity());

        String bigData = "x".repeat(8193);
        mvc.perform(post("/api/star").cookie(SESSION).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targets\":[{\"ref\":\"dz:1\",\"target_data\":{\"name\":\"" + bigData + "\"}}]}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void hubSqliteMigrationIsIdempotentAndPreservesCausalJournalAndProvenance() throws Exception {
        Path tmpHub = Files.createTempFile("hub-source-", ".sqlite3");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tmpHub);
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE favorite_subjects (
                        id INTEGER PRIMARY KEY, target_type TEXT, canonical_key TEXT,
                        ref TEXT, nd_id TEXT, aliases TEXT, data TEXT, enriched_at TEXT
                    )""");
            st.execute("""
                    CREATE TABLE play_events (
                        id INTEGER PRIMARY KEY, user_id INTEGER, event_id TEXT, ts TEXT, received_at TEXT,
                        kind TEXT, target_type TEXT, ref TEXT, nd_song_id TEXT, nd_album_id TEXT,
                        nd_artist_id TEXT, client TEXT, context TEXT, reverts_event_id TEXT,
                        mirror_pending INTEGER, target_data TEXT
                    )""");
            st.execute("""
                    CREATE TABLE navidrome_sync (
                        user_id INTEGER PRIMARY KEY, favorites_synced_at TEXT, favorites_bootstrapped_at TEXT
                    )""");
            st.execute("""
                    CREATE TABLE albums (id INTEGER PRIMARY KEY, deezer_album_id TEXT)""");
            st.execute("""
                    CREATE TABLE tracks (id INTEGER PRIMARY KEY, album_id INTEGER, nd_song_id TEXT, deezer_track_id TEXT)""");
            st.execute("""
                    CREATE TABLE imports (id INTEGER PRIMARY KEY, user_id INTEGER, status TEXT, options_json TEXT)""");
            st.execute("""
                    CREATE TABLE import_collections (id INTEGER PRIMARY KEY, import_id INTEGER, kind TEXT, selected INTEGER)""");
            st.execute("""
                    CREATE TABLE import_items (id INTEGER PRIMARY KEY, import_id INTEGER, collection_id INTEGER, ref TEXT, status TEXT, track_id INTEGER)""");

            st.execute("""
                    INSERT INTO favorite_subjects VALUES
                    (1, 'track', 'ref:dz:10', 'dz:10', 's-new', '["ref:dz:10","nd:s-old","nd:s-new"]', '{"title":"Migrated"}', '2026-10-20 10:00:00')
                    """);
            st.execute("""
                    INSERT INTO play_events VALUES
                    (1, 7, 'ev-1', '2026-10-20 10:00:00.123456', '2026-10-20 10:00:00.123456', 'like', 'track', 'dz:10', 's-old', NULL, NULL, 'pwa', NULL, NULL, 0, '{"title":"Migrated"}'),
                    (2, 7, 'ev-2', '2026-10-20 10:01:00', '2026-10-20 10:01:00', 'start', 'track', 'dz:10', 's-old', NULL, NULL, 'pwa', NULL, NULL, 0, NULL),
                    (3, 7, 'ev-3', '2026-10-21 10:00:00', '2026-10-21 10:00:00', 'like', 'track', 'dz:11', NULL, NULL, NULL, 'pwa', NULL, NULL, 1, '{"title":"RolledBack"}'),
                    (4, 7, 'ev-4', '2026-10-21 10:00:05', '2026-10-21 10:00:05', 'unlike', 'track', 'dz:11', NULL, NULL, NULL, 'pwa', NULL, 'ev-3', 0, NULL)
                    """);
            st.execute("INSERT INTO navidrome_sync VALUES (7, '2026-10-20 12:00:00', '2026-10-20 12:00:00')");
            st.execute("INSERT INTO albums VALUES (1, '555')");
            st.execute("INSERT INTO tracks VALUES (1, 1, 's-new', '10')");
            st.execute("INSERT INTO imports VALUES (1, 7, 'done', '{\"liked\":[\"s-imp\"]}')");
            st.execute("INSERT INTO import_collections VALUES (1, 1, 'likes', 1)");
            st.execute("INSERT INTO import_items VALUES (1, 1, 1, 'dz:pending-9', 'waiting', NULL)");
        }

        var first = store.migrateFromHubDb(tmpHub);
        assertEquals(1, first.subjectsCopied());
        assertEquals(3, first.eventsCopied()); // 'start' ignored
        assertEquals(1, first.syncCopied());

        var second = store.migrateFromHubDb(tmpHub);
        assertEquals(0, second.subjectsCopied());
        assertEquals(0, second.eventsCopied());
        assertEquals(0, second.syncCopied());

        var states = favorites.snapshot(7L, LocalDateTime.of(2026, 10, 26, 12, 0));
        assertTrue(states.get("track\0nd:s-new").liked());
        assertFalse(states.get("track\0ref:dz:11").liked());
        assertEquals("s-new", store.findSongForDeezerAlbum("555").orElse(null));

        STARRED_BODY.set("""
                {"song":[{"id":"s-imp"}],"album":[],"artist":[]}
                """);
        var starredRes = mvc.perform(get("/api/starred").cookie(SESSION))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refs[0]").value("dz:pending-9"))
                .andReturn().getResponse().getContentAsString();
        JsonNode subjects = JSON.readTree(starredRes).path("subjects");
        assertEquals("import", findSubjectByNdId(subjects, "s-imp").path("provenance").asText(), starredRes);
        assertEquals("own", findSubjectByNdId(subjects, "s-new").path("provenance").asText(), starredRes);
        Files.deleteIfExists(tmpHub);
    }

    @Test
    void reconcileHandlesBootstrapGraceImportQuarantineAndDoesNotResurrectOwnUnlike() throws Exception {
        UserCredentials user = new UserCredentials(7L, "qa", "qapw", false);
        LocalDateTime now = LocalDateTime.of(2026, 10, 26, 12, 0);
        store.recordImportProvenance(7L, "track", "nd:imported-1", null, false);
        store.recordImportProvenance(7L, "album", "ref:dz:alb-legacy", "dz:alb-legacy", false);

        JsonNode ndBody = JSON.readTree("""
                {
                  "song": [{"id":"own-1","starred":"2026-10-20T00:00:00Z"}, {"id":"imported-1"}],
                  "album": [{"id":"alb-legacy-guess"}],
                  "artist": []
                }
                """);
        assertEquals(1, favorites.reconcile(user, ndBody, now));
        assertEquals(0, favorites.reconcile(user, ndBody, now));

        var states = favorites.snapshot(7L, now);
        assertTrue(states.containsKey("track\0nd:own-1"));
        assertFalse(states.containsKey("track\0nd:imported-1"));
        assertFalse(states.containsKey("album\0nd:alb-legacy-guess"));

        // Own unlike at now + 30h cannot be resurrected by an older Navidrome starred timestamp.
        LocalDateTime later = now.plusHours(30);
        favorites.command(user, List.of(new FavoriteService.FavoriteTargetInput("track", null, "own-1", null, null, null)),
                false, "own-unlike", later, "pwa", null);
        // Within 24h grace window -> 0 changes
        assertEquals(0, favorites.reconcile(user, ndBody, later.plusHours(1)));
        // Past 24h grace window, stale starred timestamp (2026-10-20) -> must NOT resurrect own unlike!
        assertEquals(0, favorites.reconcile(user, ndBody, later.plusHours(25)));
        assertFalse(favorites.snapshot(7L, later.plusHours(25)).get("track\0nd:own-1").liked());
    }

    @Test
    void reconcileRetriesMirrorPendingAndEnrichesPendingAlbumAndArtistSubjects() throws Exception {
        UserCredentials user = new UserCredentials(7L, "qa", "qapw", false);
        LocalDateTime now = LocalDateTime.of(2026, 10, 26, 12, 0);

        // Track liked before ND song id arrived -> mirror_pending=1; later track link resolves nd_song_id
        String eid = favorites.record(user.id(),
                new FavoriteService.FavoriteTargetInput("track", "dz:late-1", null, null, null, null),
                true, "late-op", now, "pwa", null, null, true, true, null, now);
        assertTrue(store.mirrorPendingEventExists(user.id(), eid));

        store.upsertTrackLink("dz:late-1", "nd-late-1", "777");
        ND_CALLS.clear();
        assertEquals(0, favorites.reconcile(user, JSON.readTree("{\"song\":[],\"album\":[],\"artist\":[]}"), now));
        assertEquals(1, countEndpoint("star"));
        assertFalse(store.mirrorPendingEventExists(user.id(), eid));

        // Pending album and artist subjects (unique vs ambiguous artist name)
        var albData = JSON.createObjectNode().put("title", "Late Album");
        var artUnique = JSON.createObjectNode().put("name", "Unique Artist");
        var artDup = JSON.createObjectNode().put("name", "Dup");
        favorites.remember(new FavoriteService.FavoriteTargetInput("album", "dz:777", null, null, null, albData), List.of(), now);
        favorites.remember(new FavoriteService.FavoriteTargetInput("artist", "dz:art-1", null, null, null, artUnique), List.of(), now);
        favorites.remember(new FavoriteService.FavoriteTargetInput("artist", "dz:art-dup", null, null, null, artDup), List.of(), now);

        SONG_ALBUM_ID.set("nd-alb-777");
        favorites.enrichPendingSubjects(user);

        var subjects = store.loadSubjects(null);
        assertTrue(subjects.stream().anyMatch(s -> "album".equals(s.targetType()) && "dz:777".equals(s.ref()) && "nd-alb-777".equals(s.ndId())));
        assertTrue(subjects.stream().anyMatch(s -> "artist".equals(s.targetType()) && "dz:art-1".equals(s.ref()) && "nd-art-1".equals(s.ndId())));
        assertTrue(subjects.stream().anyMatch(s -> "artist".equals(s.targetType()) && "dz:art-dup".equals(s.ref()) && s.ndId() == null));
    }

    private static JsonNode findSubjectByNdId(JsonNode subjects, String ndId) {
        for (JsonNode s : subjects) {
            if (ndId.equals(s.path("nd_id").asText(null))) return s;
        }
        return JSON.createObjectNode();
    }

    private long countEndpoint(String ep) {
        return ND_CALLS.stream().filter(m -> ep.equals(m.getOrDefault("ep", List.of()).stream().findFirst().orElse(null))).count();
    }

    private static Map<String, List<String>> parseParams(HttpExchange ex) throws IOException {
        String raw = "POST".equalsIgnoreCase(ex.getRequestMethod())
                ? new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                : ex.getRequestURI().getRawQuery();
        Map<String, List<String>> out = new HashMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.computeIfAbsent(k, ignored -> new ArrayList<>()).add(v);
        }
        return out;
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
