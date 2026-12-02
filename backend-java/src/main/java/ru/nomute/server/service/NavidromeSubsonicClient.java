package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public NavidromeSubsonicClient(NoMuteProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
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
                String id = artist.path("id").asText("");
                if (id.isEmpty()) continue;
                String name = artist.path("name").asText("");
                int albumCount = artist.path("albumCount").asInt(0);
                String coverArt = artist.path("coverArt").asText("");
                String coverUrl = coverArt.isEmpty() ? null : coverUrl(coverArt, SMALL_COVER);
                boolean starred = isTruthyStarred(artist.get("starred"));
                artists.add(new NdArtistOut(id, name, albumCount, coverUrl, starred));
            }
        }
        return artists;
    }

    JsonNode call(UserCredentials user, String endpoint, Map<String, String> params) {
        Map<String, String> query = new LinkedHashMap<>();
        String salt = randomHex(8);
        query.put("u", user.username());
        query.put("t", md5Hex(user.password() + salt));
        query.put("s", salt);
        query.put("v", API_VERSION);
        query.put("c", CLIENT_NAME);
        query.put("f", "json");
        if (params != null) {
            params.forEach((k, v) -> {
                if (v != null) query.put(k, v);
            });
        }

        StringBuilder url = new StringBuilder(trimSlash(props.navidromeUrl()))
                .append("/rest/")
                .append(endpoint)
                .append('?');
        boolean first = true;
        for (var entry : query.entrySet()) {
            if (!first) url.append('&');
            first = false;
            url.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(url.toString()))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .GET()
                .build();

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
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome вернул HTTP " + response.statusCode());
        }

        JsonNode body;
        try {
            body = mapper.readTree(response.body()).path("subsonic-response");
        } catch (IOException ex) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome вернул некорректный ответ");
        }

        if (!"ok".equals(body.path("status").asText(""))) {
            JsonNode err = body.path("error");
            int code = err.path("code").asInt(0);
            String msg = err.path("message").asText("unknown error");
            if (code == 70) {
                throw new HubApiException(HttpStatus.NOT_FOUND, "Не найдено в библиотеке");
            }
            if (code == 50) {
                throw new HubApiException(HttpStatus.FORBIDDEN, "Нет прав на это в библиотеке");
            }
            if (code == 40 || code == 41) {
                throw new HubApiException(HttpStatus.UNAUTHORIZED, "Сессия истекла, войдите снова");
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
