package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.AccountStoreService;
import ru.nomute.server.service.FavoriteInputParser;
import ru.nomute.server.service.FavoriteInputParser.ValidationFailure;
import ru.nomute.server.service.FavoriteService;
import ru.nomute.server.service.FavoriteService.FavoriteTargetInput;
import ru.nomute.server.service.FavoriteService.FoldedState;
import ru.nomute.server.service.FavoriteStoreService;
import ru.nomute.server.service.FavoriteStoreService.SubjectRow;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;
import ru.nomute.server.service.HubSessionService.UserCredentials;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Key-protected internal favorites API for Python Hub workers and Stage C routes
 * ({@code assistant}, {@code plays}, {@code downloads}, {@code imports}, {@code mixes})
 * so Java remains the single owner of the favorites journal and subject directory.
 */
@RestController
@RequestMapping("/internal/favorites")
public class InternalFavoritesController {

    private final HubSessionService sessions;
    private final AccountStoreService accounts;
    private final FavoriteService favorites;
    private final FavoriteStoreService store;
    private final ObjectMapper mapper;

    public InternalFavoritesController(
            HubSessionService sessions,
            AccountStoreService accounts,
            FavoriteService favorites,
            FavoriteStoreService store,
            ObjectMapper mapper
    ) {
        this.sessions = sessions;
        this.accounts = accounts;
        this.favorites = favorites;
        this.store = store;
        this.mapper = mapper;
    }

    @GetMapping("/snapshot")
    public ResponseEntity<ArrayNode> snapshot(
            @RequestParam(name = "user_id", required = false) Long userId,
            @RequestParam(name = "now", required = false) String nowRaw,
            HttpServletRequest request
    ) {
        requireKey(request);
        long resolvedUserId = userId != null ? userId : sessions.requireUser(request).id();
        LocalDateTime now = nowRaw == null || nowRaw.isBlank() ? null : FavoriteStoreService.parseTimestamp(nowRaw);
        Map<String, FoldedState> states = favorites.snapshot(resolvedUserId, now);

        ArrayNode out = mapper.createArrayNode();
        for (FoldedState st : states.values()) {
            ObjectNode node = mapper.createObjectNode();
            node.put("target_type", st.targetType());
            node.put("key", st.key());
            node.put("liked", st.liked());
            putNullable(node, "since", st.since());
            node.put("event_id", st.eventId());
            putNullable(node, "event_ts", st.eventTs() == null ? null : FavoriteStoreService.iso(st.eventTs()));
            putNullable(node, "received_at", st.receivedAt() == null ? null : FavoriteStoreService.iso(st.receivedAt()));
            putNullable(node, "ref", st.ref());
            putNullable(node, "nd_id", st.ndId());
            node.set("data", st.data());
            ArrayNode aliases = node.putArray("aliases");
            st.aliases().forEach(aliases::add);
            node.put("mirror_pending", st.mirrorPending());
            out.add(node);
        }
        return noStore(out);
    }

    @PostMapping("/command")
    public ResponseEntity<ObjectNode> command(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        UserCredentials user = resolveCredentials(root, request);

        JsonNode targetsNode = root.get("targets");
        List<FavoriteTargetInput> targets = new ArrayList<>();
        if (targetsNode == null || !targetsNode.isArray()) {
            errors.add(FavoriteInputParser.error("list_type", List.of("body", "targets"), "Input should be a valid list"));
        } else {
            for (int i = 0; i < targetsNode.size(); i++) {
                FavoriteTargetInput parsed = FavoriteInputParser.parseTarget(mapper, targetsNode.get(i), List.of("body", "targets", i), errors);
                if (parsed != null) targets.add(parsed);
            }
        }
        boolean liked = FavoriteInputParser.optionalBoolean(root, "liked", true, List.of("body", "liked"), errors);
        String operation = FavoriteInputParser.optionalString(root, "operation", List.of("body", "operation"), 1, 128, errors);
        LocalDateTime ts = FavoriteInputParser.optionalTimestamp(root, "ts", List.of("body", "ts"), errors);
        String client = FavoriteInputParser.optionalString(root, "client", List.of("body", "client"), 1, 32, errors);
        String context = FavoriteInputParser.optionalString(root, "context", List.of("body", "context"), 0, 128, errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        List<String> eventIds = favorites.command(user, targets, liked, operation, ts, client == null ? "hub" : client, context);
        ObjectNode out = mapper.createObjectNode();
        ArrayNode ids = out.putArray("event_ids");
        eventIds.forEach(ids::add);
        return noStore(out);
    }

    @PostMapping("/record")
    public ResponseEntity<ObjectNode> record(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        long userId = requireUserId(root, request, errors);
        FavoriteTargetInput target = FavoriteInputParser.parseTarget(mapper, root.get("target"), List.of("body", "target"), errors);
        boolean liked = FavoriteInputParser.optionalBoolean(root, "liked", true, List.of("body", "liked"), errors);
        String operation = FavoriteInputParser.optionalString(root, "operation", List.of("body", "operation"), 1, 128, errors);
        LocalDateTime ts = FavoriteInputParser.optionalTimestamp(root, "ts", List.of("body", "ts"), errors);
        String client = FavoriteInputParser.optionalString(root, "client", List.of("body", "client"), 1, 32, errors);
        String context = FavoriteInputParser.optionalString(root, "context", List.of("body", "context"), 0, 128, errors);
        String revertsEventId = FavoriteInputParser.optionalString(root, "reverts_event_id", List.of("body", "reverts_event_id"), 1, 64, errors);
        boolean mirrorPending = FavoriteInputParser.optionalBoolean(root, "mirror_pending", false, List.of("body", "mirror_pending"), errors);
        boolean normalize = FavoriteInputParser.optionalBoolean(root, "normalize", true, List.of("body", "normalize"), errors);
        String explicitEventId = FavoriteInputParser.optionalString(root, "event_id", List.of("body", "event_id"), 1, 64, errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        String eventId = favorites.record(
                userId, target, liked, operation, ts,
                client == null ? "hub" : client, context, revertsEventId,
                mirrorPending, normalize, explicitEventId, null
        );
        return noStore(mapper.createObjectNode().put("event_id", eventId));
    }

    @PostMapping("/remember")
    public ResponseEntity<ObjectNode> remember(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        FavoriteTargetInput target = FavoriteInputParser.parseTarget(mapper, root.get("target"), List.of("body", "target"), errors);
        List<String> extraAliases = FavoriteInputParser.stringList(root, "extra_aliases", errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        SubjectRow row = favorites.remember(target, extraAliases, null);
        ObjectNode out = mapper.createObjectNode();
        out.put("id", row.id());
        out.put("target_type", row.targetType());
        out.put("canonical_key", row.canonicalKey());
        putNullable(out, "ref", row.ref());
        putNullable(out, "nd_id", row.ndId());
        ArrayNode aliases = out.putArray("aliases");
        row.aliases().forEach(aliases::add);
        out.set("data", row.data());
        return noStore(out);
    }

    @PostMapping("/clear-pending")
    public ResponseEntity<ObjectNode> clearPending(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        long userId = requireUserId(root, request, errors);
        String ref = FavoriteInputParser.optionalString(root, "ref", List.of("body", "ref"), 1, 64, errors);
        if (ref == null) errors.add(FavoriteInputParser.error("missing", List.of("body", "ref"), "Field required"));
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        store.clearPendingLikeRefs(userId, List.of(ref));
        return noStore(mapper.createObjectNode().put("ok", true));
    }

    @PostMapping("/reconcile")
    public ResponseEntity<ObjectNode> reconcile(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        UserCredentials user = resolveCredentials(root, request);
        JsonNode starred2 = root.get("starred2");
        if (starred2 == null || !starred2.isObject()) {
            errors.add(FavoriteInputParser.error("dict_type", List.of("body", "starred2"), "Input should be a valid dictionary"));
        }
        LocalDateTime now = FavoriteInputParser.optionalTimestamp(root, "now", List.of("body", "now"), errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        int changed = favorites.reconcile(user, starred2, now);
        return noStore(mapper.createObjectNode().put("changed", changed));
    }

    @PostMapping("/track-link")
    public ResponseEntity<ObjectNode> trackLink(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        String ref = FavoriteInputParser.optionalString(root, "ref", List.of("body", "ref"), 1, 64, errors);
        String ndSongId = FavoriteInputParser.optionalString(root, "nd_song_id", List.of("body", "nd_song_id"), 1, 64, errors);
        String dzAlbumId = FavoriteInputParser.optionalString(root, "deezer_album_id", List.of("body", "deezer_album_id"), 1, 32, errors);
        String dzTrackId = FavoriteInputParser.optionalString(root, "deezer_track_id", List.of("body", "deezer_track_id"), 1, 32, errors);
        Boolean explicit = null;
        JsonNode explicitNode = root.get("explicit");
        if (explicitNode != null && !explicitNode.isNull()) {
            if (!explicitNode.isBoolean()) {
                errors.add(FavoriteInputParser.error("bool_parsing", List.of("body", "explicit"), "Input should be a valid boolean"));
            } else {
                explicit = explicitNode.asBoolean();
            }
        }
        Long trackId = null;
        JsonNode trackIdNode = root.get("track_id");
        if (trackIdNode != null && !trackIdNode.isNull()) {
            if (!trackIdNode.isIntegralNumber()) {
                errors.add(FavoriteInputParser.error("int_parsing", List.of("body", "track_id"), "Input should be a valid integer"));
            } else {
                trackId = trackIdNode.asLong();
            }
        }
        if (ndSongId == null) {
            errors.add(FavoriteInputParser.error("missing", List.of("body", "nd_song_id"), "Field required"));
        }
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        if (dzTrackId == null && ref != null && ref.startsWith("dz:") && ref.length() > 3) {
            dzTrackId = ref.substring(3);
        }
        store.upsertTrackLink(ref, ndSongId, dzAlbumId);
        if (trackId != null) store.upsertLibraryTrack(trackId, ndSongId, dzTrackId, explicit);
        return noStore(mapper.createObjectNode().put("ok", true));
    }

    @PostMapping("/import-provenance")
    public ResponseEntity<ObjectNode> importProvenance(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        long userId = requireUserId(root, request, errors);
        String targetType = FavoriteInputParser.optionalString(root, "target_type", List.of("body", "target_type"), 1, 16, errors);
        String targetKey = FavoriteInputParser.optionalString(root, "target_key", List.of("body", "target_key"), 1, 128, errors);
        String ref = FavoriteInputParser.optionalString(root, "ref", List.of("body", "ref"), 1, 64, errors);
        boolean pendingLike = FavoriteInputParser.optionalBoolean(root, "pending_like", false, List.of("body", "pending_like"), errors);
        if (targetType == null) errors.add(FavoriteInputParser.error("missing", List.of("body", "target_type"), "Field required"));
        if (targetKey == null) errors.add(FavoriteInputParser.error("missing", List.of("body", "target_key"), "Field required"));
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        store.recordImportProvenance(userId, targetType, targetKey, ref, pendingLike);
        return noStore(mapper.createObjectNode().put("ok", true));
    }

    @PostMapping("/catalog-cache")
    public ResponseEntity<ObjectNode> catalogCache(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        requireKey(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        JsonNode entriesNode = root.get("entries");
        if (entriesNode == null) {
            errors.add(FavoriteInputParser.error("missing", List.of("body", "entries"), "Field required"));
        } else if (!entriesNode.isObject()) {
            errors.add(FavoriteInputParser.error("dict_type", List.of("body", "entries"), "Input should be a valid dictionary"));
        }
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        Map<String, JsonNode> entries = new java.util.LinkedHashMap<>();
        var it = entriesNode.fields();
        while (it.hasNext()) {
            var e = it.next();
            if (e.getValue().isObject()) entries.put(e.getKey(), e.getValue());
        }
        store.upsertCatalogCache(entries);
        return noStore(mapper.createObjectNode().put("ok", true));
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

    private long requireUserId(JsonNode root, HttpServletRequest request, List<Map<String, Object>> errors) {
        JsonNode uid = root.get("user_id");
        if (uid != null && !uid.isNull()) {
            if (!uid.isIntegralNumber()) {
                errors.add(FavoriteInputParser.error("int_parsing", List.of("body", "user_id"), "Input should be a valid integer"));
                return -1L;
            }
            return uid.asLong();
        }
        return sessions.requireUser(request).id();
    }

    private UserCredentials resolveCredentials(JsonNode root, HttpServletRequest request) {
        JsonNode uid = root.get("user_id");
        if (uid != null && uid.isIntegralNumber()) {
            String username = root.path("username").asText("");
            String password = root.path("password").asText("");
            boolean isAdmin = root.path("is_admin").asBoolean(false);
            if (!username.isEmpty() && !password.isEmpty()) {
                return new UserCredentials(uid.asLong(), username, password, isAdmin);
            }
            var stored = accounts.user(uid.asLong());
            if (stored == null) {
                throw new HubApiException(HttpStatus.NOT_FOUND, "Пользователь не найден");
            }
            return accounts.credentials(stored);
        }
        return sessions.requireUser(request);
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null || value.isEmpty()) node.putNull(field);
        else node.put(field, value);
    }
}
