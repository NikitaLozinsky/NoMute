package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.security.HubSecrets;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class NavidromeAdminClient {
    public record Identity(String username, boolean admin) {}
    private final NoMuteProperties props;
    private final ObjectMapper mapper;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ReentrantLock tokenLock = new ReentrantLock();
    private String token;
    private long tokenUntil;

    public NavidromeAdminClient(NoMuteProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public Identity authenticate(String username, String password) {
        subsonic("ping", username, password);
        JsonNode user = subsonic("getUser", username, password).path("user");
        String canonical = user.path("username").asText("");
        return new Identity(canonical.isBlank() ? username : canonical, user.path("adminRole").asBoolean());
    }

    private JsonNode subsonic(String endpoint, String username, String password) {
        String salt = HubSecrets.newSessionToken();
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest((password + salt).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
        String query = "?u=" + URLEncoder.encode(username, StandardCharsets.UTF_8) + "&t=" + hash + "&s=" + salt
                + "&v=1.16.1&c=nomute-java&f=json&username=" + URLEncoder.encode(username, StandardCharsets.UTF_8);
        var response = send(HttpRequest.newBuilder(URI.create(base() + "/rest/" + endpoint + query)).GET());
        if (response.statusCode() == 401) throw badCredentials();
        JsonNode root = json(response).path("subsonic-response");
        if (!root.path("status").asText().equals("ok")) {
            int code = root.path("error").path("code").asInt();
            if (code == 40 || code == 41) throw badCredentials();
            throw unavailable();
        }
        return root;
    }

    public String createUser(String username, String password, String name) {
        var response = request("POST", "/api/user", Map.of("userName", username, "password", password,
                "name", name.isBlank() ? username : name, "email", "", "isAdmin", false));
        if (response.statusCode() == 409 || (response.statusCode() == 400 && parse(response.body()).path("errors").has("userName"))) {
            throw new HubApiException(HttpStatus.CONFLICT, "Это имя уже занято, выберите другое");
        }
        String id = json(response).path("id").asText("");
        if (id.isEmpty()) throw unavailable();
        return id;
    }

    public JsonNode listUsers() {
        JsonNode users = json(request("GET", "/api/user?_start=0&_end=1000", null));
        if (!users.isArray()) throw unavailable();
        return users;
    }

    private HttpResponse<String> request(String method, String path, Object body) {
        for (boolean fresh : new boolean[]{false, true}) {
            var builder = HttpRequest.newBuilder(URI.create(base() + path)).header("X-ND-Authorization", "Bearer " + jwt(fresh));
            if (body == null) builder.GET();
            else builder.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(mapper.valueToTree(body).toString()));
            var response = send(builder);
            if (response.statusCode() != 401) return response;
        }
        throw adminRejected();
    }

    private String jwt(boolean fresh) {
        tokenLock.lock();
        try {
            if (fresh || token == null || System.nanoTime() >= tokenUntil) {
                var response = send(HttpRequest.newBuilder(URI.create(base() + "/auth/login"))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(mapper.valueToTree(
                                Map.of("username", props.navidromeAdminUser(), "password", props.navidromeAdminPassword())).toString())));
                if (response.statusCode() == 401) throw adminRejected();
                token = json(response).path("token").asText("");
                if (token.isBlank()) throw unavailable();
                tokenUntil = System.nanoTime() + Duration.ofHours(1).toNanos();
            }
            return token;
        } finally { tokenLock.unlock(); }
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) {
        try { return client.send(builder.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (IOException ex) { throw unavailable(); }
    }
    private JsonNode json(HttpResponse<String> response) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw unavailable();
        return parse(response.body());
    }
    private JsonNode parse(String body) {
        try { JsonNode value = mapper.readTree(body); if (value != null) return value; }
        catch (IOException ignored) { }
        throw unavailable();
    }
    private String base() { return props.navidromeUrl().replaceAll("/+$", ""); }
    private static HubApiException badCredentials() { return new HubApiException(HttpStatus.UNAUTHORIZED, "Неверный логин или пароль"); }
    private static HubApiException unavailable() { return new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome не отвечает"); }
    private static HubApiException adminRejected() { return new HubApiException(HttpStatus.BAD_GATEWAY, "Сервер музыки не принял учётную запись администратора"); }
}
