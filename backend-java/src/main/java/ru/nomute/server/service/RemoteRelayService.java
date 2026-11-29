package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.model.ServerModels.RemoteDownloadRequest;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Relays download queue commands from the browser to a chosen remote NoMute server
 * (e.g. a remote VPS or a LAN peer), handling optional authentication without browser CORS issues.
 */
@Service
public class RemoteRelayService {

    private final NoMuteProperties props;
    private final ObjectMapper mapper;
    private final HttpClient localCheck = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public RemoteRelayService(NoMuteProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public JsonNode relayDownload(RemoteDownloadRequest req, HttpServletRequest servletReq) {
        ensureLocalAuthenticated(servletReq);

        String targetBase = sanitizeUrl(req.target_url());
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient remoteClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .cookieHandler(cookies)
                .build();

        try {
            if (req.username() != null && !req.username().isBlank() && req.password() != null && !req.password().isEmpty()) {
                String loginJson = mapper.writeValueAsString(Map.of(
                        "username", req.username().trim(),
                        "password", req.password()
                ));
                HttpRequest loginReq = HttpRequest.newBuilder(URI.create(targetBase + "/api/auth/login"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(loginJson))
                        .build();
                HttpResponse<String> loginRes = remoteClient.send(loginReq, HttpResponse.BodyHandlers.ofString());
                if (loginRes.statusCode() < 200 || loginRes.statusCode() >= 300) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                            "Удалённый сервер отклонил вход (HTTP " + loginRes.statusCode() + ")");
                }
            }

            HttpRequest.Builder dl = HttpRequest.newBuilder(URI.create(targetBase + "/api/downloads"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(req.body())));

            if (req.username() == null || req.username().isBlank()) {
                String cookie = servletReq.getHeader("Cookie");
                if (cookie != null && !cookie.isBlank()) {
                    dl.header("Cookie", cookie);
                }
            }

            HttpResponse<String> dlRes = remoteClient.send(dl.build(), HttpResponse.BodyHandlers.ofString());
            if (dlRes.statusCode() == 401) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                        "Удалённый сервер требует логин/пароль (укажите в настройках сервера назначения)");
            }
            if (dlRes.statusCode() < 200 || dlRes.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Удалённый сервер вернул HTTP " + dlRes.statusCode() + ": " + dlRes.body());
            }
            return dlRes.body() == null || dlRes.body().isBlank()
                    ? mapper.createObjectNode().put("ok", true)
                    : mapper.readTree(dlRes.body());
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Не удалось связаться с удалённым сервером: " + e.getMessage());
        }
    }

    private void ensureLocalAuthenticated(HttpServletRequest servletReq) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(trimSlash(props.pythonHubUrl()) + "/api/auth/me"))
                .timeout(Duration.ofSeconds(4))
                .GET();
        String cookie = servletReq.getHeader("Cookie");
        if (cookie != null && !cookie.isBlank()) b.header("Cookie", cookie);
        String auth = servletReq.getHeader("Authorization");
        if (auth != null && !auth.isBlank()) b.header("Authorization", auth);
        try {
            HttpResponse<Void> res = localCheck.send(b.build(), HttpResponse.BodyHandlers.discarding());
            if (res.statusCode() == 401) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход");
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Python Sidecar недоступен");
        }
    }

    private static String sanitizeUrl(String raw) {
        String url = trimSlash(raw);
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Укажите http:// или https:// адрес сервера");
        }
        return url;
    }

    private static String trimSlash(String value) {
        return value == null ? "" : value.trim().replaceAll("/+$", "");
    }
}
