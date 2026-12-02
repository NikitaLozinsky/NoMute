package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.server.ResponseStatusException;
import ru.nomute.server.config.NoMuteProperties;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Serves the built NoMute Web/PWA static bundle directly from the Java server with SPA fallback.
 */
@Controller
public class SpaController {

    private final Path staticRoot;

    public SpaController(NoMuteProperties props) {
        this.staticRoot = Path.of(props.staticDir()).toAbsolutePath().normalize();
    }

    @PostMapping("/share-target")
    public ResponseEntity<Void> shareTarget(@CookieValue(name = "hm_session", defaultValue = "") String session) {
        // Without the service worker, the PWA must ask the user to share again.
        String location = session.isEmpty() ? "/#/login?next=share" : "/#/share?fallback=1";
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(location)).build();
    }

    @GetMapping({
            "/",
            "/manifest.webmanifest",
            "/sw.js",
            "/robots.txt",
            "/favicon.ico",
            "/assets/**",
            "/icons/**",
            "/{p:^(?!api$|app$|healthz$|share-target$|internal$)[^\\.]*$}",
            "/{p:^(?!api$|app$|assets$|icons$|internal$)[^\\.]+}/**"
    })
    public ResponseEntity<Resource> serveStaticOrSpa(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri.startsWith("/api/") || uri.startsWith("/app/") || uri.startsWith("/internal/") || "/healthz".equals(uri)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        String rel = uri.replaceFirst("^/+", "");
        if (!rel.isEmpty()) {
            Path candidate = staticRoot.resolve(rel).normalize();
            if (candidate.startsWith(staticRoot) && Files.isRegularFile(candidate)) {
                return buildFileResponse(candidate, rel.startsWith("assets/"));
            }
        }

        Path index = staticRoot.resolve("index.html");
        if (!Files.isRegularFile(index)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Web bundle not built");
        }
        return buildFileResponse(index, false);
    }

    private ResponseEntity<Resource> buildFileResponse(Path file, boolean immutableAsset) {
        MediaType type = MediaTypeFactory.getMediaType(file.getFileName().toString())
                .orElse(MediaType.APPLICATION_OCTET_STREAM);
        CacheControl cache = immutableAsset
                ? CacheControl.maxAge(Duration.ofDays(365)).cachePublic()
                : CacheControl.noCache();
        return ResponseEntity.ok()
                .contentType(type)
                .cacheControl(cache)
                .body(new FileSystemResource(file));
    }
}
