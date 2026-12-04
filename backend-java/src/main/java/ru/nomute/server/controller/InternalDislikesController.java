package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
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
 * Internal gateway endpoints exposing Java-owned dislikes to Python Hub recommendations and play bridges.
 */
@RestController
@RequestMapping("/internal/dislikes")
public class InternalDislikesController {

    private final HubSessionService sessions;
    private final DislikeStoreService store;
    private final ObjectMapper mapper;

    public InternalDislikesController(HubSessionService sessions, DislikeStoreService store, ObjectMapper mapper) {
        this.sessions = sessions;
        this.store = store;
        this.mapper = mapper;
    }

    @GetMapping
    public ResponseEntity<List<DislikeOut>> list(
            @RequestParam("user_id") long userId,
            @RequestParam(value = "before", required = false) String before,
            HttpServletRequest request
    ) {
        requireKey(request);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(store.listDislikes(userId, before));
    }

    @PostMapping("/add")
    public ResponseEntity<?> add(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        long userId = requireUserId(root, errors);
        String ref = FavoriteInputParser.optionalString(root, "ref", List.of("body", "ref"), 0, 64, errors);
        String ndSongId = FavoriteInputParser.optionalString(root, "nd_song_id", List.of("body", "nd_song_id"), 0, 64, errors);
        String artistRef = FavoriteInputParser.optionalString(root, "artist_ref", List.of("body", "artist_ref"), 0, 64, errors);
        String artist = FavoriteInputParser.optionalString(root, "artist", List.of("body", "artist"), 0, 512, errors);
        String title = FavoriteInputParser.optionalString(root, "title", List.of("body", "title"), 0, 512, errors);
        String source = FavoriteInputParser.optionalString(root, "source", List.of("body", "source"), 1, 32, errors);
        if (source == null) source = "pwa";
        boolean complete = FavoriteInputParser.optionalBoolean(root, "complete", true, List.of("body", "complete"), errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        DislikeOut out = store.addDislike(userId, ref, ndSongId, artistRef, artist, title, source, complete);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(out == null ? mapper.nullNode() : out);
    }

    @PostMapping("/remove")
    public ResponseEntity<Map<String, Integer>> remove(
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request
    ) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        long userId = requireUserId(root, errors);
        String ref = FavoriteInputParser.optionalString(root, "ref", List.of("body", "ref"), 0, 64, errors);
        String ndSongId = FavoriteInputParser.optionalString(root, "nd_song_id", List.of("body", "nd_song_id"), 0, 64, errors);
        String artistRef = FavoriteInputParser.optionalString(root, "artist_ref", List.of("body", "artist_ref"), 0, 64, errors);
        boolean complete = FavoriteInputParser.optionalBoolean(root, "complete", true, List.of("body", "complete"), errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        int removed = store.removeDislikes(userId, ref, ndSongId, artistRef, complete);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(Map.of("removed", removed));
    }

    @DeleteMapping("/{dislikeId}")
    public ResponseEntity<Map<String, Integer>> deleteById(
            @PathVariable long dislikeId,
            @RequestParam("user_id") long userId,
            HttpServletRequest request
    ) {
        requireKey(request);
        DislikeOut removed = store.removeDislikeById(userId, dislikeId);
        if (removed == null) {
            throw new HubApiException(HttpStatus.NOT_FOUND, "Не найдено");
        }
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(Map.of("removed", 1));
    }

    @ExceptionHandler(ValidationFailure.class)
    public ResponseEntity<Map<String, Object>> handleValidation(ValidationFailure ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }

    private void requireKey(HttpServletRequest request) {
        if (!sessions.acceptsInternalKey(request.getHeader(HubSessionService.INTERNAL_KEY_HEADER))) {
            throw new HubApiException(HttpStatus.FORBIDDEN, "Доступ запрещён");
        }
    }

    private static long requireUserId(JsonNode root, List<Map<String, Object>> errors) {
        JsonNode node = root.get("user_id");
        if (node == null || node.isNull()) {
            errors.add(FavoriteInputParser.error("missing", List.of("body", "user_id"), "Field required"));
            return -1L;
        }
        if (!node.isIntegralNumber()) {
            errors.add(FavoriteInputParser.error("int_parsing", List.of("body", "user_id"), "Input should be a valid integer"));
            return -1L;
        }
        long id = node.asLong();
        if (id < 1) {
            errors.add(FavoriteInputParser.error("greater_than_equal", List.of("body", "user_id"), "Input should be greater than or equal to 1"));
        }
        return id;
    }
}
