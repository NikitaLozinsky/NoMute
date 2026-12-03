package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.model.ServerModels.NdArtistOut;
import ru.nomute.server.service.HubSessionService.UserCredentials;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Subsonic/OpenSubsonic API client talking directly to Navidrome on behalf of the authenticated user
 * (token auth: {@code t = md5(password + salt)}).
 */
@Service
public class NavidromeSubsonicClient {

    private static final String API_VERSION = "1.16.1";
    private static final String CLIENT_NAME = "nomute-java";
    private static final int SMALL_COVER = 300;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final NoMuteProperties props;
    private final ObjectMapper mapper;
    private final JsonNode casefoldExceptions;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public NavidromeSubsonicClient(NoMuteProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
        // Unicode full folding differs from lowercasing (expansions, Cherokee, ligatures).
        try (var in = getClass().getResourceAsStream("/subsonic-casefold.json")) {
            this.casefoldExceptions = mapper.readTree(in);
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot load Unicode case folding", ex);
        }
    }

    public List<NdArtistOut> getArtists(UserCredentials user) {
        JsonNode root = call(user, "getArtists", Map.of());
        JsonNode index = root.path("artists").path("index");
        if (!index.isArray()) {
            return List.of();
        }
        List<NdArtistOut> artists = new ArrayList<>();
        for (JsonNode group : index) {
            JsonNode items = group.path("artist");
            if (!items.isArray()) continue;
            for (JsonNode artist : items) {
                if (!artist.path("id").asText("").isEmpty()) artists.add(artistOut(artist));
            }
        }
        return artists;
    }

    public List<ObjectNode> getAlbums(UserCredentials user, String type, int size, Number offset) {
        return albums(call(user, "getAlbumList2", Map.of("type", type, "size", "" + size, "offset", "" + offset))
                .path("albumList2").path("album"));
    }

    public ObjectNode getArtist(UserCredentials user, String id) {
        JsonNode artist = call(user, "getArtist", Map.of("id", id)).path("artist");
        if (artist.path("id").asText("").isEmpty()) {
            throw new HubApiException(HttpStatus.NOT_FOUND, "Исполнитель не найден");
        }
        List<JsonNode> sorted = new ArrayList<>();
        artist.path("album").forEach(sorted::add);
        sorted.sort(Comparator.<JsonNode, Boolean>comparing(x -> x.path("year").asInt() == 0)
                .thenComparing(Comparator.comparingInt((JsonNode x) -> x.path("year").asInt()).reversed())
                .thenComparing(x -> casefold(albumTitle(x)))
                .thenComparing(x -> x.path("id").asText("")));
        ObjectNode out = mapper.createObjectNode();
        out.set("artist", mapper.valueToTree(artistOut(artist)));
        out.set("albums", mapper.valueToTree(sorted.stream().map(this::albumOut).toList()));
        return out;
    }

    public ObjectNode getHome(UserCredentials user) {
        ObjectNode out = mapper.createObjectNode();
        for (String type : List.of("recent", "frequent", "newest", "starred")) {
            out.set(type, mapper.valueToTree(getAlbums(user, type, 15, 0)));
        }
        var radio = new ArrayList<>(getArtists(user));
        radio.sort(Comparator.comparing(NdArtistOut::starred).reversed()
                .thenComparing(Comparator.comparingInt(NdArtistOut::album_count).reversed())
                .thenComparing(x -> casefold(x.name())));
        out.set("radio", mapper.valueToTree(radio.stream().limit(30).toList()));
        return out;
    }

    public JsonNode getStarred2(UserCredentials user) {
        JsonNode body = call(user, "getStarred2", Map.of()).path("starred2");
        if (!body.isObject()) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome: Incomplete getStarred2 response");
        }
        return body;
    }

    public JsonNode getSong(UserCredentials user, String songId) {
        return call(user, "getSong", Map.of("id", songId)).path("song");
    }

    public JsonNode searchArtists(UserCredentials user, String query, int count) {
        return call(user, "search3", Map.of("query", query, "songCount", 0, "artistCount", count))
                .path("searchResult3").path("artist");
    }

    public void star(UserCredentials user, String targetType, List<String> ids) {
        mutateStars(user, "star", targetType, ids);
    }

    public void unstar(UserCredentials user, String targetType, List<String> ids) {
        mutateStars(user, "unstar", targetType, ids);
    }

    private void mutateStars(UserCredentials user, String endpoint, String targetType, List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        String param = switch (targetType) {
            case "track" -> "id";
            case "album" -> "albumId";
            case "artist" -> "artistId";
            default -> throw new IllegalArgumentException("Unsupported favorite target type: " + targetType);
        };
        command(user, endpoint, Map.of(param, ids), "Не найдено в библиотеке");
    }

    public ResponseEntity<byte[]> getCover(UserCredentials user, String id, Integer size) {
        var params = new LinkedHashMap<String, String>();
        params.put("id", id);
        if (size != null) params.put("size", size.toString());
        HttpResponse<byte[]> response;
        try {
            response = httpClient.send(request(user, "getCoverArt", params), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Запрос к Navidrome прерван");
        } catch (IOException ex) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome не отвечает");
        }
        String kind = response.headers().firstValue("content-type").orElse("");
        if (response.statusCode() != 200 || !kind.startsWith("image/")) {
            throw new HubApiException(HttpStatus.NOT_FOUND, "Нет обложки");
        }
        return ResponseEntity.ok().header("Content-Type", kind)
                .header("Cache-Control", "private, max-age=86400").body(response.body());
    }

    private List<ObjectNode> albums(JsonNode items) {
        List<ObjectNode> out = new ArrayList<>();
        items.forEach(a -> out.add(albumOut(a)));
        return out;
    }

    ObjectNode albumOut(JsonNode a) {
        ObjectNode out = mapper.createObjectNode();
        out.put("id", a.path("id").asText());
        out.put("title", albumTitle(a));
        out.put("artist", a.path("artist").asText(""));
        out.set("artist_id", a.path("artistId").isMissingNode() ? mapper.nullNode() : a.get("artistId"));
        if (a.path("year").asInt() == 0) out.putNull("year");
        else out.put("year", a.path("year").asInt());
        out.put("song_count", a.path("songCount").asInt());
        out.put("duration_s", a.path("duration").asInt());
        String cover = a.path("coverArt").asText("");
        out.put("cover_url", cover.isEmpty() ? null : coverUrl(cover, SMALL_COVER));
        out.put("starred", isTruthyStarred(a.get("starred")));
        out.putNull("tracks");
        return out;
    }

    NdArtistOut artistOut(JsonNode a) {
        String cover = a.path("coverArt").asText("");
        return new NdArtistOut(a.path("id").asText(), a.path("name").asText(""), a.path("albumCount").asInt(),
                cover.isEmpty() ? null : coverUrl(cover, SMALL_COVER), isTruthyStarred(a.get("starred")));
    }

    private static String albumTitle(JsonNode a) {
        String name = a.path("name").asText("");
        return name.isEmpty() ? a.path("title").asText("") : name;
    }

    String casefold(String value) {
        StringBuilder out = new StringBuilder();
        value.codePoints().forEach(cp -> {
            String ch = new String(Character.toChars(cp));
            out.append(casefoldExceptions.path(ch).asText(ch.toLowerCase(Locale.ROOT)));
        });
        return out.toString();
    }

    private HttpRequest request(UserCredentials user, String endpoint, Map<String, ?> params) {
        return request(user, endpoint, params, false);
    }

    private HttpRequest request(UserCredentials user, String endpoint, Map<String, ?> params, boolean form) {
        Map<String, Object> query = new LinkedHashMap<>();
        String salt = randomHex(8);
        query.put("u", user.username());
        query.put("t", md5Hex(user.password() + salt));
        query.put("s", salt);
        query.put("v", API_VERSION);
        query.put("c", CLIENT_NAME);
        query.put("f", "json");
        query.putAll(params);
        StringBuilder encoded = new StringBuilder();
        for (var entry : query.entrySet()) {
            var values = entry.getValue() instanceof Iterable<?> items ? items : List.of(entry.getValue());
            for (Object value : values) {
                if (!encoded.isEmpty()) encoded.append('&');
                encoded.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)).append('=')
                        .append(URLEncoder.encode(value.toString(), StandardCharsets.UTF_8));
            }
        }
        String url = trimSlash(props.navidromeUrl()) + "/rest/" + endpoint;
        var builder = HttpRequest.newBuilder(URI.create(url + (form ? "" : "?" + encoded))).timeout(Duration.ofSeconds(30));
        // Commands use POST: large lists must not hit URI limits or be retried as idempotent GETs.
        return form ? builder.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encoded.toString())).build() : builder.GET().build();
    }

    JsonNode call(UserCredentials user, String endpoint, Map<String, ?> params) {
        return call(user, endpoint, params, "Не найдено в библиотеке");
    }

    JsonNode call(UserCredentials user, String endpoint, Map<String, ?> params, String notFound) {
        return exchange(request(user, endpoint, params), notFound);
    }

    JsonNode command(UserCredentials user, String endpoint, Map<String, ?> params, String notFound) {
        return exchange(request(user, endpoint, params, true), notFound);
    }

    private JsonNode exchange(HttpRequest req, String notFound) {
        HttpResponse<String> response;
        try {
            response = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Запрос к Navidrome прерван");
        } catch (IOException ex) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome не отвечает");
        }

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome не отвечает");
        }

        JsonNode body;
        try {
            JsonNode parsed = mapper.readTree(response.body());
            if (parsed == null || !parsed.isObject()) throw new IOException("Expected Subsonic object");
            body = parsed.path("subsonic-response");
        } catch (IOException ex) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome вернул некорректный ответ");
        }

        if (!"ok".equals(body.path("status").asText(""))) {
            JsonNode err = body.path("error");
            int code = err.path("code").asInt(0);
            String msg = err.path("message").asText("unknown error");
            if (code == 70) {
                throw new HubApiException(HttpStatus.NOT_FOUND, notFound);
            }
            if (code == 50) {
                throw new HubApiException(HttpStatus.FORBIDDEN, "Нет прав на это в библиотеке");
            }
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome: " + msg);
        }
        return body;
    }

    static String coverUrl(String coverId, int size) {
        return "/api/nd/cover/" + quotePathSegment(coverId) + "?size=" + size;
    }

    /** Matches Python {@code urllib.parse.quote(value, safe="")}. */
    static String quotePathSegment(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 2);
        char[] hex = "0123456789ABCDEF".toCharArray();
        for (byte raw : bytes) {
            int b = raw & 0xFF;
            if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '-' || b == '_' || b == '.' || b == '~') {
                out.append((char) b);
            } else {
                out.append('%').append(hex[b >>> 4]).append(hex[b & 0x0F]);
            }
        }
        return out.toString();
    }

    private static boolean isTruthyStarred(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return false;
        if (node.isBoolean()) return node.asBoolean();
        if (node.isNumber()) return node.asDouble() != 0;
        if (node.isContainerNode()) return !node.isEmpty();
        return !node.asText("").isEmpty();
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String md5Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("MD5 unavailable", ex);
        }
    }

    private static String trimSlash(String value) {
        return value == null ? "" : value.replaceAll("/+$", "");
    }
}
