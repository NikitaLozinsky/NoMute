package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.DislikeStoreService;
import ru.nomute.server.service.DislikeStoreService.DislikeOut;
import ru.nomute.server.service.FavoriteInputParser;
import ru.nomute.server.service.FavoriteInputParser.ValidationFailure;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Serves {@code /api/dislikes} directly from Java SQLite when {@code nomute.local-dislikes-enabled=true}.
 */
@RestController
@RequestMapping("/api/dislikes")
@ConditionalOnProperty(prefix = "nomute", name = "local-dislikes-enabled", havingValue = "true")
public class DislikeController {

    private final HubSessionService sessions;
    private final DislikeStoreService store;
    private final ObjectMapper mapper;

    public DislikeController(HubSessionService sessions, DislikeStoreService store, ObjectMapper mapper) {
        this.sessions = sessions;
        this.store = store;
        this.mapper = mapper;
    }

    @GetMapping
    public List<DislikeOut> list(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        return store.listDislikes(user.id(), null);
    }

    @PostMapping
    public DislikeOut add(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        var user = sessions.requireUser(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();

        String ref = FavoriteInputParser.optionalString(root, "ref", List.of("body", "ref"), 0, 64, errors);
        String ndSongId = FavoriteInputParser.optionalString(root, "nd_song_id", List.of("body", "nd_song_id"), 0, 64, errors);
        String artistRef = FavoriteInputParser.optionalString(root, "artist_ref", List.of("body", "artist_ref"), 0, 64, errors);
        String artist = FavoriteInputParser.optionalString(root, "artist", List.of("body", "artist"), 0, 512, errors);
        String title = FavoriteInputParser.optionalString(root, "title", List.of("body", "title"), 0, 512, errors);
        String context = FavoriteInputParser.optionalString(root, "context", List.of("body", "context"), 0, 128, errors);

        String client = "pwa";
        JsonNode clientNode = root.get("client");
        if (clientNode != null && !clientNode.isNull()) {
            if (!clientNode.isTextual()) {
                errors.add(FavoriteInputParser.error("string_type", List.of("body", "client"), "Input should be a valid string"));
            } else {
                String c = clientNode.asText();
                if (c.isEmpty()) {
                    errors.add(FavoriteInputParser.error("string_too_short", List.of("body", "client"), "String should have at least 1 character"));
                } else if (c.length() > 32) {
                    errors.add(FavoriteInputParser.error("string_too_long", List.of("body", "client"), "String should have at most 32 characters"));
                } else {
                    client = c;
                }
            }
        }

        boolean hasTrack = nonEmpty(ref) || nonEmpty(ndSongId);
        boolean hasArtist = nonEmpty(artistRef);
        if (errors.isEmpty() && hasTrack == hasArtist) {
            errors.add(FavoriteInputParser.error("value_error", List.of("body"),
                    "Value error, a track (ref / nd_song_id) or an artist (artist_ref)"));
        }
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        DislikeOut out = store.addDislike(
                user.id(),
                ref,
                ndSongId,
                artistRef,
                artist,
                title,
                DislikeStoreService.dislikeSource(client),
                true
        );
        if (out == null) {
            throw new HubApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Внутренняя ошибка сервера");
        }
        store.notifyHubDislikeEvent(
                user.id(),
                HubSessionService.extractSessionToken(request),
                "dislike",
                nonEmpty(out.artist_ref()) ? out.artist_ref() : out.ref(),
                out.nd_song_id(),
                client,
                context,
                nonEmpty(out.artist_ref()) ? "artist" : "track"
        );
        return out;
    }

    @DeleteMapping
    public Map<String, Integer> remove(
            @RequestParam(required = false) String ref,
            @RequestParam(value = "nd_song_id", required = false) String ndSongId,
            @RequestParam(value = "artist_ref", required = false) String artistRef,
            @RequestParam(defaultValue = "pwa") String client,
            HttpServletRequest request
    ) {
        var user = sessions.requireUser(request);
        if (!nonEmpty(ref) && !nonEmpty(ndSongId) && !nonEmpty(artistRef)) {
            throw new HubApiException(HttpStatus.BAD_REQUEST, "Укажите трек или исполнителя");
        }
        int n = store.removeDislikes(user.id(), ref, ndSongId, artistRef, true);
        if (n > 0) {
            String trimmedClient = client == null || client.isBlank() ? "pwa" : client.substring(0, Math.min(32, client.length()));
            store.notifyHubDislikeEvent(
                    user.id(),
                    HubSessionService.extractSessionToken(request),
                    "undislike",
                    nonEmpty(artistRef) ? artistRef : ref,
                    ndSongId,
                    trimmedClient,
                    null,
                    nonEmpty(artistRef) ? "artist" : "track"
            );
        }
        return Map.of("removed", n);
    }

    @DeleteMapping("/{dislikeId}")
    public Map<String, Integer> removeOne(@PathVariable long dislikeId, HttpServletRequest request) {
        var user = sessions.requireUser(request);
        DislikeOut removed = store.removeDislikeById(user.id(), dislikeId);
        if (removed == null) {
            throw new HubApiException(HttpStatus.NOT_FOUND, "Не найдено");
        }
        store.notifyHubDislikeEvent(
                user.id(),
                HubSessionService.extractSessionToken(request),
                "undislike",
                nonEmpty(removed.artist_ref()) ? removed.artist_ref() : removed.ref(),
                removed.nd_song_id(),
                "pwa",
                null,
                nonEmpty(removed.artist_ref()) ? "artist" : "track"
        );
        return Map.of("removed", 1);
    }

    @ExceptionHandler(ValidationFailure.class)
    public ResponseEntity<Map<String, Object>> handleValidation(ValidationFailure ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }

    private static boolean nonEmpty(String s) {
        return s != null && !s.isEmpty();
    }
}
