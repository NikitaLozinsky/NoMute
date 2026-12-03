package ru.nomute.server.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.FavoriteService;
import ru.nomute.server.service.FavoriteService.FavoriteTargetInput;
import ru.nomute.server.service.FavoriteService.StarCommandInput;
import ru.nomute.server.service.FavoriteStoreService;
import ru.nomute.server.service.HubSessionService;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Handles {@code GET /api/starred} and {@code POST /api/star} directly in Java
 * with full schema and error parity against the Python Hub implementation.
 */
@RestController
@ConditionalOnProperty(prefix = "nomute", name = "local-favorites-enabled", havingValue = "true")
public class FavoriteController {

    private static final Set<String> VALID_TARGET_TYPES = Set.of("track", "album", "artist");

    private final HubSessionService sessions;
    private final FavoriteService favorites;
    private final ObjectMapper mapper;

    public FavoriteController(HubSessionService sessions, FavoriteService favorites, ObjectMapper mapper) {
        this.sessions = sessions;
        this.favorites = favorites;
        this.mapper = mapper;
    }

    @GetMapping("/api/starred")
    public ObjectNode starred(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        return favorites.starred(user);
    }

    @PostMapping("/api/star")
    public ObjectNode star(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        var user = sessions.requireUser(request);
        StarCommandInput input = parseStarInput(rawBody);
        return favorites.star(user, input);
    }

    private StarCommandInput parseStarInput(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new ValidationFailure(List.of(error("missing", List.of("body"), "Field required")));
        }
        JsonNode root;
        try {
            root = mapper.readTree(new String(rawBody, StandardCharsets.UTF_8));
        } catch (JsonProcessingException ex) {
            throw new ValidationFailure(List.of(error("json_invalid", List.of("body"), "Invalid JSON")));
        }
        if (root == null || !root.isObject()) {
            throw new ValidationFailure(List.of(error("model_type", List.of("body"), "Input should be a valid dictionary")));
        }

        List<Map<String, Object>> errors = new ArrayList<>();
        List<FavoriteTargetInput> targets = new ArrayList<>();

        JsonNode targetsNode = root.get("targets");
        if (targetsNode != null && !targetsNode.isNull()) {
            if (!targetsNode.isArray()) {
                errors.add(error("list_type", List.of("body", "targets"), "Input should be a valid list"));
            } else {
                if (targetsNode.size() > 500) {
                    errors.add(error("too_long", List.of("body", "targets"), "List should have at most 500 items"));
                }
                for (int i = 0; i < targetsNode.size(); i++) {
                    FavoriteTargetInput parsed = parseTarget(targetsNode.get(i), i, errors);
                    if (parsed != null) targets.add(parsed);
                }
            }
        }

        List<String> songIds = stringList(root, "song_ids", errors);
        List<String> albumIds = stringList(root, "album_ids", errors);
        List<String> artistIds = stringList(root, "artist_ids", errors);
        List<String> refs = stringList(root, "refs", errors);

        for (String id : songIds) targets.add(new FavoriteTargetInput("track", null, id, null, null, null));
        for (String id : albumIds) targets.add(new FavoriteTargetInput("album", null, null, id, null, null));
        for (String id : artistIds) targets.add(new FavoriteTargetInput("artist", null, null, null, id, null));
        for (String r : refs) targets.add(new FavoriteTargetInput("track", r, null, null, null, null));

        boolean unstar = false;
        JsonNode unstarNode = root.get("unstar");
        if (unstarNode != null && !unstarNode.isNull()) {
            if (!unstarNode.isBoolean()) {
                errors.add(error("bool_parsing", List.of("body", "unstar"), "Input should be a valid boolean"));
            } else {
                unstar = unstarNode.asBoolean();
            }
        }

        String catalogAlbumRef = optionalString(root, "catalog_album_ref", null, null, errors);
        String eventId = optionalString(root, "event_id", 1, 64, errors);
        String client = optionalString(root, "client", 1, 32, errors);
        if (client == null && (root.get("client") == null || root.get("client").isNull())) {
            client = "pwa";
        }
        String context = optionalString(root, "context", 0, 128, errors);

        LocalDateTime ts = null;
        JsonNode tsNode = root.get("ts");
        if (tsNode != null && !tsNode.isNull()) {
            if (!tsNode.isTextual()) {
                errors.add(error("datetime_parsing", List.of("body", "ts"), "Input should be a valid datetime"));
            } else {
                ts = FavoriteStoreService.parseTimestamp(tsNode.asText());
                if (ts == null) {
                    errors.add(error("datetime_parsing", List.of("body", "ts"), "Input should be a valid datetime"));
                }
            }
        }

        if (!errors.isEmpty()) {
            throw new ValidationFailure(errors);
        }

        return new StarCommandInput(
                targets,
                catalogAlbumRef,
                unstar,
                !refs.isEmpty(),
                refs,
                eventId,
                ts,
                client,
                context
        );
    }

    private FavoriteTargetInput parseTarget(JsonNode node, int index, List<Map<String, Object>> errors) {
        if (node == null || !node.isObject()) {
            errors.add(error("model_type", List.of("body", "targets", index), "Input should be a valid dictionary"));
            return null;
        }
        String targetType = "track";
        JsonNode typeNode = node.get("target_type");
        if (typeNode != null && !typeNode.isNull()) {
            if (!typeNode.isTextual() || !VALID_TARGET_TYPES.contains(typeNode.asText())) {
                errors.add(error("literal_error", List.of("body", "targets", index, "target_type"),
                        "Input should be 'track', 'album' or 'artist'"));
                return null;
            }
            targetType = typeNode.asText();
        }

        String ref = optionalNestedString(node, "ref", index, 1, 64, errors);
        String ndSongId = optionalNestedString(node, "nd_song_id", index, 1, 64, errors);
        String ndAlbumId = optionalNestedString(node, "nd_album_id", index, 1, 64, errors);
        String ndArtistId = optionalNestedString(node, "nd_artist_id", index, 1, 64, errors);

        ObjectNode targetData = null;
        JsonNode tdNode = node.get("target_data");
        if (tdNode != null && !tdNode.isNull()) {
            if (!tdNode.isObject()) {
                errors.add(error("dict_type", List.of("body", "targets", index, "target_data"),
                        "Input should be a valid dictionary"));
            } else {
                try {
                    String serialized = mapper.writeValueAsString(tdNode);
                    if (serialized.length() > 8192) {
                        errors.add(error("value_error", List.of("body", "targets", index),
                                "target_data exceeds 8192 characters"));
                    } else {
                        targetData = (ObjectNode) tdNode;
                    }
                } catch (JsonProcessingException ex) {
                    errors.add(error("value_error", List.of("body", "targets", index, "target_data"),
                            "Invalid target_data"));
                }
            }
        }

        String matchingId = switch (targetType) {
            case "track" -> ndSongId;
            case "album" -> ndAlbumId;
            case "artist" -> ndArtistId;
            default -> null;
        };
        boolean hasOtherId = switch (targetType) {
            case "track" -> hasText(ndAlbumId) || hasText(ndArtistId);
            case "album" -> hasText(ndSongId) || hasText(ndArtistId);
            case "artist" -> hasText(ndSongId) || hasText(ndAlbumId);
            default -> false;
        };
        if ((!hasText(ref) && !hasText(matchingId)) || hasOtherId) {
            errors.add(error("value_error", List.of("body", "targets", index),
                    "ref or matching nd_song_id/nd_album_id/nd_artist_id is required; identifiers must name exactly one target type"));
        }
        return new FavoriteTargetInput(targetType, ref, ndSongId, ndAlbumId, ndArtistId, targetData);
    }

    private static List<String> stringList(JsonNode root, String field, List<Map<String, Object>> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) {
            errors.add(error("list_type", List.of("body", field), "Input should be a valid list"));
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            if (!item.isTextual()) {
                errors.add(error("string_type", List.of("body", field, i), "Input should be a valid string"));
            } else {
                out.add(item.asText());
            }
        }
        return out;
    }

    private static String optionalString(JsonNode root, String field, Integer minLen, Integer maxLen,
                                         List<Map<String, Object>> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) {
            errors.add(error("string_type", List.of("body", field), "Input should be a valid string"));
            return null;
        }
        String val = node.asText();
        if (minLen != null && val.length() < minLen) {
            errors.add(error("string_too_short", List.of("body", field), "String should have at least " + minLen + " characters"));
        }
        if (maxLen != null && val.length() > maxLen) {
            errors.add(error("string_too_long", List.of("body", field), "String should have at most " + maxLen + " characters"));
        }
        return val;
    }

    private static String optionalNestedString(JsonNode node, String field, int index, int minLen, int maxLen,
                                               List<Map<String, Object>> errors) {
        JsonNode valNode = node.get(field);
        if (valNode == null || valNode.isNull()) return null;
        if (!valNode.isTextual()) {
            errors.add(error("string_type", List.of("body", "targets", index, field), "Input should be a valid string"));
            return null;
        }
        String val = valNode.asText();
        if (val.length() < minLen) {
            errors.add(error("string_too_short", List.of("body", "targets", index, field),
                    "String should have at least " + minLen + " character"));
        }
        if (val.length() > maxLen) {
            errors.add(error("string_too_long", List.of("body", "targets", index, field),
                    "String should have at most " + maxLen + " characters"));
        }
        return val;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isEmpty();
    }

    private static Map<String, Object> error(String type, List<Object> loc, String msg) {
        return Map.of("type", type, "loc", loc, "msg", msg);
    }

    private static class ValidationFailure extends RuntimeException {
        final List<Map<String, Object>> detail;

        ValidationFailure(List<Map<String, Object>> detail) {
            this.detail = detail;
        }
    }

    @ExceptionHandler(ValidationFailure.class)
    public ResponseEntity<Map<String, Object>> handleValidation(ValidationFailure ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }
}
