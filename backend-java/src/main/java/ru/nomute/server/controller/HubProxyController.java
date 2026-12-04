package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import ru.nomute.server.config.NoMuteProperties;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Strangler Fig reverse proxy forwarding remaining /api/** and /app/** routes
 * to the Python media/worker sidecar while streaming SSE and audio payloads without buffering.
 */
@Controller
@Order(Ordered.LOWEST_PRECEDENCE - 20)
public class HubProxyController {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "http2-settings", "expect",
            "host", "content-length"
    );

    private final NoMuteProperties props;
    private final HttpClient proxyClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public HubProxyController(NoMuteProperties props) {
        this.props = props;
    }

    @RequestMapping({"/api/**", "/app/**", "/share-target"})
    public StreamingResponseBody proxyToPythonSidecar(
            HttpServletRequest req,
            HttpServletResponse resp
    ) throws IOException {
        if (props.localAuthEnabled() && (req.getRequestURI().equals("/api/auth") || req.getRequestURI().startsWith("/api/auth/"))) {
            resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
            resp.setContentType("application/json;charset=UTF-8");
            return out -> out.write("{\"detail\":\"Not Found\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (props.localAuthEnabled() && (req.getRequestURI().equals("/api/admin/invites")
                || req.getRequestURI().startsWith("/api/admin/invites/"))) {
            resp.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            resp.setHeader("Allow", req.getRequestURI().equals("/api/admin/invites") ? "GET, HEAD, POST" : "DELETE");
            resp.setContentType("application/json;charset=UTF-8");
            return out -> out.write("{\"detail\":\"Method Not Allowed\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (props.localFavoritesEnabled() && ("/api/starred".equals(req.getRequestURI()) || "/api/star".equals(req.getRequestURI()))) {
            resp.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            resp.setContentType("application/json;charset=UTF-8");
            return out -> out.write("{\"detail\":\"Method Not Allowed\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (props.localEventsEnabled() && "/api/events".equals(req.getRequestURI())) {
            resp.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            resp.setHeader("Allow", "GET, HEAD");
            resp.setContentType("application/json;charset=UTF-8");
            return out -> out.write("{\"detail\":\"Method Not Allowed\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (props.localSearchHistoryEnabled() && "/api/search/history".equals(req.getRequestURI())) {
            resp.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            resp.setHeader("Allow", "GET, HEAD, POST, DELETE");
            resp.setContentType("application/json;charset=UTF-8");
            return out -> out.write("{\"detail\":\"Method Not Allowed\"}".getBytes(StandardCharsets.UTF_8));
        }
        if (props.localDislikesEnabled() && ("/api/dislikes".equals(req.getRequestURI())
                || req.getRequestURI().startsWith("/api/dislikes/"))) {
            resp.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            resp.setHeader("Allow", "/api/dislikes".equals(req.getRequestURI()) ? "GET, HEAD, POST, DELETE" : "DELETE");
            resp.setContentType("application/json;charset=UTF-8");
            return out -> out.write("{\"detail\":\"Method Not Allowed\"}".getBytes(StandardCharsets.UTF_8));
        }
        String target = buildTargetUri(req);

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofMinutes(15));

        for (String name : Collections.list(req.getHeaderNames())) {
            String lower = name.toLowerCase();
            if (HOP_BY_HOP.contains(lower)) continue;
            for (String value : Collections.list(req.getHeaders(name))) {
                builder.header(name, value);
            }
        }
        if (req.getHeader("X-Forwarded-Host") == null && req.getHeader("Host") != null) {
            builder.header("X-Forwarded-Host", req.getHeader("Host"));
        }
        if (req.getHeader("X-Forwarded-Proto") == null) {
            builder.header("X-Forwarded-Proto", req.getScheme());
        }
        String remoteAddr = req.getRemoteAddr();
        if (remoteAddr != null && !remoteAddr.isBlank()) {
            List<String> existingForwardedFor = Collections.list(req.getHeaders("X-Forwarded-For")).stream()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            String forwardedFor = existingForwardedFor.isEmpty()
                    ? remoteAddr
                    : String.join(", ", existingForwardedFor) + ", " + remoteAddr;
            builder.setHeader("X-Forwarded-For", forwardedFor);
        }

        long contentLength = req.getContentLengthLong();
        String method = req.getMethod().toUpperCase(Locale.ROOT);
        boolean sendBody = mayHaveBody(method) && contentLength != 0;
        InputStream requestBody = sendBody ? req.getInputStream() : InputStream.nullInputStream();
        AtomicReference<InputStream> body = new AtomicReference<>(requestBody);
        if ("GET".equals(method)) {
            builder.GET();
        } else if ("HEAD".equals(method)) {
            builder.HEAD();
        } else if (!sendBody) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.ofInputStream(() -> body.getAndSet(null));
            if (contentLength > 0) {
                publisher = HttpRequest.BodyPublishers.fromPublisher(publisher, contentLength);
            }
            builder.method(method, publisher);
        }

        HttpResponse<InputStream> upstream;
        try (requestBody) {
            upstream = proxyClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException ex) {
            return badGateway(resp, "Java :: HubProxyController (sidecar unreachable)",
                    "{\"detail\":\"Медиа-воркер (Python Hub sidecar) недоступен\"}");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return badGateway(resp, "Java :: HubProxyController (interrupted)",
                    "{\"detail\":\"Запрос к медиа-воркеру прерван\"}");
        }

        resp.setStatus(upstream.statusCode());
        for (var entry : upstream.headers().map().entrySet()) {
            String key = entry.getKey();
            if (key == null) continue;
            String lower = key.toLowerCase();
            if (HOP_BY_HOP.contains(lower)) continue;
            List<String> values = entry.getValue();
            if ("x-hub-handler".equals(lower) && !values.isEmpty()) {
                resp.setHeader("X-Hub-Handler", "[proxy -> hub] " + values.getFirst());
                continue;
            }
            for (String val : values) {
                resp.addHeader(key, val);
            }
        }
        if (resp.getHeader("X-Hub-Handler") == null) {
            resp.setHeader("X-Hub-Handler", "[proxy -> hub] " + req.getMethod() + " " + req.getRequestURI());
        }

        boolean isSse = upstream.headers().firstValue("content-type")
                .map(v -> v.toLowerCase().contains("text/event-stream"))
                .orElse(false);

        return outputStream -> {
            try (InputStream in = upstream.body()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    outputStream.write(buf, 0, n);
                    if (isSse) {
                        outputStream.flush();
                    }
                }
            }
        };
    }

    private static StreamingResponseBody badGateway(HttpServletResponse resp, String handlerHeader, String jsonBody) {
        byte[] err = jsonBody.getBytes(StandardCharsets.UTF_8);
        resp.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
        resp.setContentType("application/json;charset=UTF-8");
        resp.setContentLength(err.length);
        resp.setHeader("Connection", "close");
        resp.setHeader("X-Hub-Handler", handlerHeader);
        return out -> {
            out.write(err);
            out.flush();
        };
    }

    private String buildTargetUri(HttpServletRequest req) {
        String base = props.pythonHubUrl().replaceAll("/+$", "");
        String query = req.getQueryString();
        return base + req.getRequestURI() + (query != null && !query.isEmpty() ? "?" + query : "");
    }

    private static boolean mayHaveBody(String method) {
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method);
    }
}
