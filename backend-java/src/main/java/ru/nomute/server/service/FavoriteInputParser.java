package ru.nomute.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.nomute.server.service.FavoriteService.FavoriteTargetInput;
import ru.nomute.server.service.FavoriteService.StarCommandInput;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared Pydantic-compatible JSON parser and validator for {@link FavoriteTargetInput}
 * and {@link StarCommandInput} used by both public and internal favorite controllers.
 */
public final class FavoriteInputParser {

    private static final Set<String> VALID_TARGET_TYPES = Set.of("track", "album", "artist");

    public static final class ValidationFailure extends RuntimeException {
        public final List<Map<String, Object>> detail;

        public ValidationFailure(List<Map<String, Object>> detail) {
            this.detail = detail;
        }
    }

    private FavoriteInputParser() {}

    public static JsonNode parseObject(ObjectMapper mapper, byte[] rawBody) {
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
        return root;
    }

    public static StarCommandInput parseStarInput(ObjectMapper mapper, byte[] rawBody) {
        JsonNode root = parseObject(mapper, rawBody);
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
                    FavoriteTargetInput parsed = parseTarget(mapper, targetsNode.get(i), List.of("body", "targets", i), errors);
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

        boolean unstar = optionalBoolean(root, "unstar", false, List.of("body", "unstar"), errors);
        String catalogAlbumRef = optionalString(root, "catalog_album_ref", List.of("body", "catalog_album_ref"), null, null, errors);
        String eventId = optionalString(root, "event_id", List.of("body", "event_id"), 1, 64, errors);
        String client = optionalString(root, "client", List.of("body", "client"), 1, 32, errors);
        if (client == null && (root.get("client") == null || root.get("client").isNull())) {
            client = "pwa";
        }
        String context = optionalString(root, "context", List.of("body", "context"), 0, 128, errors);
        LocalDateTime ts = optionalTimestamp(root, "ts", List.of("body", "ts"), errors);

        if (!errors.isEmpty()) {
            throw new ValidationFailure(errors);
        }

        return new StarCommandInput(targets, catalogAlbumRef, unstar, !refs.isEmpty(), refs, eventId, ts, client, context);
    }

    public static FavoriteTargetInput parseTarget(ObjectMapper mapper, JsonNode node, List<Object> locPrefix,
                                                  List<Map<String, Object>> errors) {
        if (node == null || !node.isObject()) {
            errors.add(error("model_type", locPrefix, "Input should be a valid dictionary"));
            return null;
        }
        String targetType = "track";
        JsonNode typeNode = node.get("target_type");
        if (typeNode != null && !typeNode.isNull()) {
            if (!typeNode.isTextual() || !VALID_TARGET_TYPES.contains(typeNode.asText())) {
                errors.add(error("literal_error", append(locPrefix, "target_type"),
                        "Input should be 'track', 'album' or 'artist'"));
                return null;
            }
            targetType = typeNode.asText();
        }

        String ref = optionalString(node, "ref", append(locPrefix, "ref"), 1, 64, errors);
        String ndSongId = optionalString(node, "nd_song_id", append(locPrefix, "nd_song_id"), 1, 64, errors);
        String ndAlbumId = optionalString(node, "nd_album_id", append(locPrefix, "nd_album_id"), 1, 64, errors);
        String ndArtistId = optionalString(node, "nd_artist_id", append(locPrefix, "nd_artist_id"), 1, 64, errors);

        ObjectNode targetData = null;
        JsonNode tdNode = node.get("target_data");
        if (tdNode != null && !tdNode.isNull()) {
            if (!tdNode.isObject()) {
                errors.add(error("dict_type", append(locPrefix, "target_data"), "Input should be a valid dictionary"));
            } else {
                try {
                    if (mapper.writeValueAsString(tdNode).length() > 8192) {
                        errors.add(error("value_error", locPrefix, "target_data exceeds 8192 characters"));
                    } else {
                        targetData = (ObjectNode) tdNode;
                    }
                } catch (JsonProcessingException ex) {
                    errors.add(error("value_error", append(locPrefix, "target_data"), "Invalid target_data"));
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
            errors.add(error("value_error", locPrefix,
                    "ref or matching nd_song_id/nd_album_id/nd_artist_id is required; identifiers must name exactly one target type"));
        }
        return new FavoriteTargetInput(targetType, ref, ndSongId, ndAlbumId, ndArtistId, targetData);
    }

    public static boolean optionalBoolean(JsonNode root, String field, boolean fallback,
                                          List<Object> loc, List<Map<String, Object>> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) return fallback;
        if (!node.isBoolean()) {
            errors.add(error("bool_parsing", loc, "Input should be a valid boolean"));
            return fallback;
        }
        return node.asBoolean();
    }

    public static LocalDateTime optionalTimestamp(JsonNode root, String field, List<Object> loc,
                                                  List<Map<String, Object>> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) {
            errors.add(error("datetime_parsing", loc, "Input should be a valid datetime"));
            return null;
        }
        LocalDateTime ts = FavoriteStoreService.parseTimestamp(node.asText());
        if (ts == null) {
            errors.add(error("datetime_parsing", loc, "Input should be a valid datetime"));
        }
        return ts;
    }

    public static List<String> stringList(JsonNode root, String field, List<Map<String, Object>> errors) {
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

    public static String optionalString(JsonNode root, String field, List<Object> loc, Integer minLen, Integer maxLen,
                                        List<Map<String, Object>> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) {
            errors.add(error("string_type", loc, "Input should be a valid string"));
            return null;
        }
        String val = node.asText();
        if (minLen != null && val.length() < minLen) {
            errors.add(error("string_too_short", loc, "String should have at least " + minLen + " characters"));
        }
        if (maxLen != null && val.length() > maxLen) {
            errors.add(error("string_too_long", loc, "String should have at most " + maxLen + " characters"));
        }
        return val;
    }

    public static Map<String, Object> error(String type, List<Object> loc, String msg) {
        return Map.of("type", type, "loc", loc, "msg", msg);
    }

    private static List<Object> append(List<Object> base, Object extra) {
        List<Object> out = new ArrayList<>(base.size() + 1);
        out.addAll(base);
        out.add(extra);
        return out;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isEmpty();
    }
}
