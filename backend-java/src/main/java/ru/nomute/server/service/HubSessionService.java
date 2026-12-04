package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Resolves {@code hm_session} locally after auth cutover, or through Hub in legacy mode.
 */
@Service
public class HubSessionService {

    public static final String SESSION_COOKIE = "hm_session";
    public static final String INTERNAL_KEY_HEADER = "X-NoMute-Internal-Key";
    private static final String INTERNAL_KEY_DOMAIN = "nomute-internal-auth-v1";

    public record UserCredentials(long id, String username, String password, boolean isAdmin) {}

    private final NoMuteProperties props;
    private final ObjectMapper mapper;
    private final AccountStoreService accounts;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public HubSessionService(NoMuteProperties props, ObjectMapper mapper, AccountStoreService accounts) {
        this.props = props;
        this.mapper = mapper;
        this.accounts = accounts;
    }

    public UserCredentials requireUser(HttpServletRequest request) {
        if (props.localAuthEnabled()) return accounts.credentials(accounts.requireUser(request));
        JsonNode root = internalCall(request, "/internal/session", null);
        long id = root.path("id").asLong(-1);
        String username = root.path("username").asText("");
        String password = root.path("password").asText("");
        boolean isAdmin = root.path("is_admin").asBoolean(false);
        if (id < 0 || username.isEmpty() || password.isEmpty()) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Некорректный ответ сервиса авторизации");
        }
        return new UserCredentials(id, username, password, isAdmin);
    }

    public JsonNode libraryContext(HttpServletRequest request, JsonNode songs, boolean includeLikes) {
        var payload = mapper.createObjectNode();
        var ids = payload.putArray("song_ids");
        for (JsonNode song : songs) {
            String id = song.path("id").asText("");
            if (!id.isEmpty()) ids.add(id);
        }
        payload.put("include_likes", includeLikes);
        JsonNode context = internalCall(request, "/internal/library-context", payload);
        if (!context.path("tracks").isObject() || !context.path("states").isArray()
                || !context.path("pending").isArray() || !context.path("cached").isObject()) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Некорректный ответ сервиса авторизации");
        }
        return context;
    }

    public static final class InvalidPlaylistInput extends RuntimeException {
        public final JsonNode detail;
        InvalidPlaylistInput(JsonNode detail) { this.detail = detail; }
    }

    public JsonNode playlistInput(HttpServletRequest request, String operation, byte[] body) {
        JsonNode input = internalCall(request, "/internal/playlist-input/" + operation,
                body == null ? new byte[0] : body, request.getContentType());
        if (("create".equals(operation) && !input.path("name").isTextual())
                || (!"create".equals(operation) && !input.path("add".equals(operation) ? "song_ids" : "indexes").isArray())) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Некорректный ответ сервиса авторизации");
        }
        for (JsonNode value : input.path("add".equals(operation) ? "song_ids" : "indexes")) {
            if (("add".equals(operation) && !value.isTextual()) || ("remove".equals(operation) && !value.isIntegralNumber())) {
                throw new HubApiException(HttpStatus.BAD_GATEWAY, "Некорректный ответ сервиса авторизации");
            }
        }
        return input;
    }

    private JsonNode internalCall(HttpServletRequest request, String path, JsonNode payload) {
        return internalCall(request, path, payload == null ? null : payload.toString().getBytes(StandardCharsets.UTF_8), "application/json");
    }

    private JsonNode internalCall(HttpServletRequest request, String path, byte[] payload, String contentType) {
        boolean playlistInput = path.startsWith("/internal/playlist-input/");
        String token = extractSessionToken(request);
        if (token == null && !playlistInput) {
            throw new HubApiException(HttpStatus.UNAUTHORIZED, "Требуется вход");
        }
        String key = resolveInternalKey();
        String base = trimSlash(props.pythonHubUrl());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header(INTERNAL_KEY_HEADER, key);
        if (token != null) builder.header("Cookie", SESSION_COOKIE + "=" + token);
        if (contentType != null) builder.header("Content-Type", contentType);
        HttpRequest hubReq = payload == null ? builder.GET().build()
                : builder.POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(hubReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Запрос авторизации прерван");
        } catch (IOException ex) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Сервис авторизации недоступен");
        }

        if (response.statusCode() == 401) {
            throw new HubApiException(HttpStatus.UNAUTHORIZED, readDetail(response.body(), "Требуется вход"));
        }
        if (playlistInput && response.statusCode() == 422) {
            try {
                JsonNode error = mapper.readTree(response.body());
                if (error != null && error.path("detail").isArray()) throw new InvalidPlaylistInput(error.path("detail"));
            } catch (IOException ignored) { /* Reject an invalid internal error response. */ }
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Некорректный ответ сервиса авторизации");
        }
        if (playlistInput && response.statusCode() == 500) {
            throw new HubApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Внутренняя ошибка сервера");
        }
        if (response.statusCode() != 200) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Сервис авторизации недоступен");
        }

        try {
            JsonNode root = mapper.readTree(response.body());
            if (root == null || !root.isObject()) throw new IOException("Expected object");
            return root;
        } catch (IOException ex) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Некорректный ответ сервиса авторизации");
        }
    }

    public static String extractSessionToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (SESSION_COOKIE.equals(cookie.getName())) {
                    String val = sanitizeToken(cookie.getValue());
                    if (val != null) return val;
                }
            }
        }
        return null;
    }

    private static String sanitizeToken(String raw) {
        if (raw == null || raw.isBlank()) return null;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == ';') {
                return null;
            }
        }
        return raw;
    }

    public boolean acceptsInternalKey(String supplied) {
        if (supplied == null || supplied.isEmpty()) return false;
        if (props.internalSecret().isBlank() && props.hubSecretKey().isBlank()) return false;
        return java.security.MessageDigest.isEqual(resolveInternalKey().getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private String resolveInternalKey() {
        return resolveInternalKey(props);
    }

    public static String resolveInternalKey(NoMuteProperties props) {
        if (props.internalSecret() != null && !props.internalSecret().isBlank()) {
            return props.internalSecret().trim();
        }
        String hubSecret = props.hubSecretKey();
        if (hubSecret == null || hubSecret.isBlank()) {
            throw new HubApiException(HttpStatus.BAD_GATEWAY, "Внутренний ключ авторизации не настроен");
        }
        return deriveInternalKey(hubSecret);
    }

    static String deriveInternalKey(String hubSecret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hubSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(INTERNAL_KEY_DOMAIN.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    private String readDetail(String body, String fallback) {
        if (body == null || body.isBlank()) return fallback;
        try {
            JsonNode detail = mapper.readTree(body).get("detail");
            if (detail != null && detail.isTextual() && !detail.asText().isBlank()) {
                return detail.asText();
            }
        } catch (IOException ignored) {
            // Use fallback message if body is not valid JSON.
        }
        return fallback;
    }

    private static String trimSlash(String value) {
        return value == null ? "" : value.replaceAll("/+$", "");
    }
}
