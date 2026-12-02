package ru.nomute.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class MediaLibTests {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    static final com.fasterxml.jackson.databind.JsonNode FIXTURE;
    static {
        try (var in = MediaLibTests.class.getResourceAsStream("/medialib/liked.json")) {
            FIXTURE = JSON.readTree(in);
        } catch (IOException ex) { throw new ExceptionInInitializerError(ex); }
    }
    static final java.util.concurrent.atomic.AtomicReference<String> CONTEXT_MODE = new java.util.concurrent.atomic.AtomicReference<>("ok");
    static HttpServer hub;
    static HttpServer nd;
    static final List<Map<String, String>> calls = new CopyOnWriteArrayList<>();
    static final Cookie SESSION = new Cookie("hm_session", "valid");
    static final String ALBUMS = """
            [{"id":"a1","name":"No year"},{"id":"a2","name":"Б","year":1988},
             {"id":"a3","name":"а","year":1988},{"id":"a4","title":"New","year":1990,"coverArt":"a b"}]
            """;

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry r) throws Exception {
        hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/internal/session", ex -> {
            if (!"test-internal-key".equals(ex.getRequestHeaders().getFirst("X-NoMute-Internal-Key"))) {
                json(ex, 403, "{}");
            } else if (!"hm_session=valid".equals(ex.getRequestHeaders().getFirst("Cookie"))) {
                json(ex, 401, "{\"detail\":\"Сессия истекла, войдите снова\"}");
            } else {
                json(ex, 200, "{\"id\":1,\"username\":\"admin\",\"password\":\"test-password\",\"is_admin\":false}");
            }
        });
        hub.createContext("/internal/library-context", ex -> {
            assertEquals("test-internal-key", ex.getRequestHeaders().getFirst("X-NoMute-Internal-Key"));
            assertEquals("hm_session=valid", ex.getRequestHeaders().getFirst("Cookie"));
            assertEquals("POST", ex.getRequestMethod());
            var payload = JSON.readTree(ex.getRequestBody());
            var expectedIds = "playlist".equals(CONTEXT_MODE.get()) ? "[\"ndK\",\"ndZ\",\"ndK\"]" : "[\"ndK\",\"ndZ\"]";
            assertEquals(JSON.readTree(expectedIds), payload.path("song_ids"));
            String mode = CONTEXT_MODE.get();
            if ("down".equals(mode)) { ex.close(); return; }
            if ("expired".equals(mode)) { json(ex, 401, "{\"detail\":\"Сессия истекла, войдите снова\"}"); return; }
            json(ex, 200, "bad".equals(mode) ? "{}" : FIXTURE.path("context").toString());
        });
        // Public Hub routes deliberately fail: migrated routes must never use the proxy.
        hub.createContext("/api/", ex -> json(ex, 500, "{}"));
        hub.createContext("/api/playlists", ex -> {
            assertEquals("hm_session=valid", ex.getRequestHeaders().getFirst("Cookie"));
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            json(ex, 200, JSON.createObjectNode().put("method", ex.getRequestMethod()).put("body", body).toString());
        });
        hub.start();
        nd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nd.createContext("/rest/", MediaLibTests::subsonic);
        nd.start();
        r.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + hub.getAddress().getPort());
        r.add("nomute.navidrome-url", () -> "http://127.0.0.1:" + nd.getAddress().getPort());
        r.add("nomute.internal-secret", () -> "test-internal-key");
        var data = Files.createTempDirectory("nomute-medialib-tests");
        r.add("nomute.data-dir", data::toString);
        r.add("nomute.static-dir", data::toString);
    }

    static void subsonic(HttpExchange ex) throws IOException {
        var q = new HashMap<String, String>();
        for (String pair : ex.getRequestURI().getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        String method = ex.getRequestURI().getPath().substring("/rest/".length());
        q.put("method", method);
        calls.add(q);
        try {
            String token = HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                    .digest(("test-password" + q.get("s")).getBytes(StandardCharsets.UTF_8)));
            if (!"admin".equals(q.get("u")) || !token.equals(q.get("t"))) {
                json(ex, 400, "{}");
                return;
            }
        } catch (Exception e) { throw new IOException(e); }
        String id = q.get("id");
        if ("down".equals(id)) { ex.close(); return; }
        if ("http-error".equals(id)) { json(ex, 503, "{}"); return; }
        if ("empty-json".equals(id)) { json(ex, 200, ""); return; }
        if ("bad-json".equals(id)) { json(ex, 200, "broken"); return; }
        if ("error".equals(id) || "auth-error".equals(id) || "forbidden".equals(id)) {
            int code = "error".equals(id) ? 70 : "forbidden".equals(id) ? 50 : 40;
            json(ex, 200, "{\"subsonic-response\":{\"status\":\"failed\",\"error\":{\"code\":" + code + ",\"message\":\"failed\"}}}");
            return;
        }
        if ("getCoverArt".equals(method)) {
                if ("missing".equals(id)) { json(ex, 200, "{}"); return; }
                byte[] bytes = {(byte) 255, (byte) 216, 0, (byte) 255};
                ex.getResponseHeaders().set("Content-Type", "image/jpeg");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
                return;
            }
        if ("getPlaylists".equals(method) && "list-down".equals(CONTEXT_MODE.get())) { ex.close(); return; }
        if ("getArtist".equals(method) && "unicode".equals(id)) {
            json(ex, 200, """
                    {"subsonic-response":{"status":"ok","artist":{"id":"unicode","album":[
                    {"id":"z","name":"Straße","year":2020},{"id":"a","name":"STRASSE","year":2020},
                    {"id":"f","name":"ﬃ","year":2020},{"id":"n","name":"ffi","year":2020}]}}}
                    """);
            return;
        }
        String body = switch (method) {
            case "getPlaylists" -> "\"playlists\":{\"playlist\":" + FIXTURE.path("playlists") + "}";
            case "getPlaylist" -> "\"playlist\":" + ("missing".equals(id) ? "{}" : FIXTURE.path("playlist").toString());
            case "getAlbum" -> "\"album\":" + ("missing".equals(id) ? "{}" : FIXTURE.path("album").toString());
            case "getStarred2" -> "\"starred2\":" + FIXTURE.path("body");
            case "getArtist" -> "\"artist\":" + ("missing".equals(id) ? "{}" : "{\"id\":\"ar1\",\"name\":\"Кино\",\"album\":" + ALBUMS + "}");
            case "getAlbumList2" -> "\"albumList2\":{\"album\":" + ALBUMS + "}";
            case "getArtists" -> "\"artists\":{\"index\":[{\"artist\":[{\"id\":\"ar2\",\"name\":\"Other\",\"albumCount\":99},{\"id\":\"ar1\",\"name\":\"Кино\",\"starred\":\"date\"}]}]}";
            default -> throw new IOException("Unexpected Subsonic method " + method);
        };
        json(ex, 200, "{\"subsonic-response\":{\"status\":\"ok\"," + body + "}}");
    }

    static void json(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @AfterAll
    static void stop() { hub.stop(0); nd.stop(0); }
    @Autowired MockMvc mvc;

    @Test
    void sessionRequiredForEveryRoute() throws Exception {
        for (String path : List.of("/artists/ar1", "/albums", "/home", "/cover/al1", "/albums/al1", "/liked")) {
            mvc.perform(get("/api/nd" + path)).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.detail").value("Требуется вход"));
            mvc.perform(get("/api/nd" + path).cookie(new Cookie("hm_session", "expired")))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail").value("Сессия истекла, войдите снова"));
        }
    }

    @Test
    void artistSortAndErrorContract() throws Exception {
        mvc.perform(get("/api/nd/artists/ar1").cookie(SESSION)).andExpect(status().isOk())
                .andExpect(header().string("X-Hub-Handler", "Java :: MediaLibController.artist()"))
                .andExpect(jsonPath("$.artist.name").value("Кино"))
                .andExpect(jsonPath("$.albums[*].id").value(org.hamcrest.Matchers.contains("a4", "a3", "a2", "a1")));
        for (var pair : Map.of("missing", "Исполнитель не найден", "error", "Не найдено в библиотеке").entrySet()) {
            mvc.perform(get("/api/nd/artists/" + pair.getKey()).cookie(SESSION))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value(pair.getValue()));
        }
        mvc.perform(get("/api/nd/artists/auth-error").cookie(SESSION))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.detail").value("Navidrome: failed"));
        mvc.perform(get("/api/nd/artists/forbidden").cookie(SESSION)).andExpect(status().isForbidden());
        for (String id : List.of("bad-json", "empty-json", "http-error")) {
            mvc.perform(get("/api/nd/artists/" + id).cookie(SESSION)).andExpect(status().isBadGateway());
        }
    }

    @Test
    void albumListAndHomeContract() throws Exception {
        calls.clear();
        mvc.perform(get("/api/nd/albums?type=newest&offset=50&size=25").cookie(SESSION))
                .andExpect(status().isOk()).andExpect(jsonPath("$[3].title").value("New"))
                .andExpect(jsonPath("$[0]").value(org.hamcrest.Matchers.hasKey("tracks")))
                .andExpect(jsonPath("$[0].year").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$[3].cover_url").value("/api/nd/cover/a%20b?size=300"));
        assertEquals("50", calls.getFirst().get("offset"));
        assertEquals("25", calls.getFirst().get("size"));
        assertEquals("newest", calls.getFirst().get("type"));
        calls.clear();
        mvc.perform(get("/api/nd/home").cookie(SESSION)).andExpect(status().isOk())
                .andExpect(jsonPath("$.recent.length()").value(4)).andExpect(jsonPath("$.frequent.length()").value(4))
                .andExpect(jsonPath("$.newest.length()").value(4)).andExpect(jsonPath("$.starred.length()").value(4))
                .andExpect(jsonPath("$.radio[*].id").value(org.hamcrest.Matchers.contains("ar1", "ar2")));
        assertEquals(List.of("recent", "frequent", "newest", "starred"), calls.stream()
                .filter(q -> "getAlbumList2".equals(q.get("method"))).map(q -> q.get("type")).toList());
        assertTrue(calls.stream().filter(q -> "getAlbumList2".equals(q.get("method")))
                .allMatch(q -> "15".equals(q.get("size")) && "0".equals(q.get("offset"))));
    }

    @Test
    void invalidQueriesMatchHubValidation() throws Exception {
        for (String query : List.of("size=0", "size=501", "offset=-1", "size=abc")) {
            mvc.perform(get("/api/nd/albums?" + query).cookie(SESSION)).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.detail[0].loc[0]").value("query"));
        }
        mvc.perform(get("/api/nd/albums?type=bad").cookie(SESSION)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("type: one of recent, frequent, newest, starred, alphabeticalByName, alphabeticalByArtist, random"));
        for (String size : List.of("31", "1501", "bad")) {
            mvc.perform(get("/api/nd/cover/al1?size=" + size).cookie(SESSION)).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.detail[0].loc[1]").value("size"));
        }
    }

    @Test
    void binaryCoversAndFailures() throws Exception {
        for (String query : List.of("", "?size=300")) {
            calls.clear();
            mvc.perform(get("/api/nd/cover/al1" + query).cookie(SESSION)).andExpect(status().isOk())
                    .andExpect(header().string("Content-Type", "image/jpeg"))
                    .andExpect(header().string("Cache-Control", "private, max-age=86400"))
                    .andExpect(content().bytes(new byte[]{(byte) 255, (byte) 216, 0, (byte) 255}));
            assertEquals(query.isEmpty() ? null : "300", calls.getFirst().get("size"));
        }
        mvc.perform(get("/api/nd/cover/missing").cookie(SESSION)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Нет обложки"));
        mvc.perform(get("/api/nd/cover/down").cookie(SESSION)).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.detail").value("Navidrome не отвечает"));
    }

    @Test
    void albumsAndLikedMatchStandalonePythonGoldenResponses() throws Exception {
        for (var pair : Map.of("/albums/al1", "expected_album", "/liked", "expected").entrySet()) {
            var result = mvc.perform(get("/api/nd" + pair.getKey()).cookie(SESSION))
                    .andExpect(status().isOk()).andReturn();
            assertEquals(FIXTURE.path(pair.getValue()), JSON.readTree(result.getResponse().getContentAsString()));
        }
        mvc.perform(get("/api/nd/albums/missing").cookie(SESSION)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Альбом не найден"));
        mvc.perform(get("/api/nd/albums/error").cookie(SESSION)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Не найдено в библиотеке"));
    }

    @Test
    void contextFailuresDoNotReturnPartialOrStaleLibraryData() throws Exception {
        try {
            for (String mode : List.of("down", "bad", "expired")) {
                CONTEXT_MODE.set(mode);
                for (String path : List.of("/albums/al1", "/liked")) {
                    mvc.perform(get("/api/nd" + path).cookie(SESSION))
                            .andExpect(status().is("expired".equals(mode) ? 401 : 502))
                            .andExpect(jsonPath("$.detail").isString());
                }
            }
        } finally { CONTEXT_MODE.set("ok"); }
    }

    @Test
    void unicodeCasefoldAndExtendedQueryValuesMatchPython() throws Exception {
        mvc.perform(get("/api/nd/artists/unicode").cookie(SESSION)).andExpect(status().isOk())
                .andExpect(jsonPath("$.albums[*].id").value(org.hamcrest.Matchers.contains("f", "n", "a", "z")));
        calls.clear();
        mvc.perform(get("/api/nd/albums?offset=99999999999999999999&size=25.0").cookie(SESSION))
                .andExpect(status().isOk());
        assertEquals("99999999999999999999", calls.getFirst().get("offset"));
        assertEquals("25", calls.getFirst().get("size"));
        mvc.perform(get("/api/nd/albums?type=").cookie(SESSION)).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/nd/albums?size=1e2").cookie(SESSION)).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/nd/albums?size=0&offset=-1").cookie(SESSION)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail.length()").value(2));
    }

    @Test
    void playlistReadsMatchPythonAndPreserveDuplicateTrackPositions() throws Exception {
        var listing = mvc.perform(get("/api/playlists").cookie(SESSION)).andExpect(status().isOk()).andReturn();
        assertEquals(FIXTURE.path("expected_playlists"), JSON.readTree(listing.getResponse().getContentAsString()));
        try {
            CONTEXT_MODE.set("playlist");
            var page = mvc.perform(get("/api/playlists/pl1").cookie(SESSION)).andExpect(status().isOk())
                    .andExpect(header().string("X-Hub-Handler", "Java :: PlaylistController.playlist()"))
                    .andReturn();
            assertEquals(FIXTURE.path("expected_playlist"), JSON.readTree(page.getResponse().getContentAsString()));
        } finally { CONTEXT_MODE.set("ok"); }
        for (String id : List.of("missing", "error")) {
            mvc.perform(get("/api/playlists/" + id).cookie(SESSION)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.detail").value("Плейлист не найден"));
        }
        mvc.perform(get("/api/playlists/forbidden").cookie(SESSION)).andExpect(status().isForbidden());
        mvc.perform(get("/api/playlists/down").cookie(SESSION)).andExpect(status().isBadGateway());
        for (String path : List.of("/api/playlists", "/api/playlists/pl1")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).cookie(new Cookie("hm_session", "expired"))).andExpect(status().isUnauthorized());
        }
        try {
            CONTEXT_MODE.set("list-down");
            mvc.perform(get("/api/playlists").cookie(SESSION)).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.detail").value("Внутренняя ошибка сервера"));
        } finally { CONTEXT_MODE.set("ok"); }
    }

    @Test
    void playlistMutationsStillGoThroughHubProxy() throws Exception {
        for (String path : List.of("/api/playlists", "/api/playlists/pl1/add", "/api/playlists/pl1/remove")) {
            var pending = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                    .cookie(SESSION).contentType("application/json").content("{\"name\":\"Road\"}"))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(pending))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.method").value("POST"))
                    .andExpect(jsonPath("$.body").value("{\"name\":\"Road\"}"));
        }
        var pending = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/playlists/pl1")
                .cookie(SESSION)).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(pending))
                .andExpect(status().isOk()).andExpect(jsonPath("$.method").value("DELETE"));
    }

    @Test
    void internalDataBoundaryIsNotPubliclyRouted() throws Exception {
        mvc.perform(get("/internal/library-context")).andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/internal/library-context")
                .contentType("application/json").content("{}")).andExpect(status().isNotFound());
    }
}
