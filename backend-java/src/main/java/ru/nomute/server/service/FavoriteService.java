package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.service.FavoriteStoreService.EventInput;
import ru.nomute.server.service.FavoriteStoreService.SubjectRow;
import ru.nomute.server.service.FavoriteStoreService.TrackPair;
import ru.nomute.server.service.FavoriteStoreService.TypeKey;
import ru.nomute.server.service.HubSessionService.UserCredentials;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Typed favorite decisions, alias directory, Navidrome command execution,
 * and reconciliation matching Python Hub's {@code app.favorites} and {@code /api/starred}, {@code /api/star}.
 */
@Service
public class FavoriteService {

    public static final Duration GRACE = Duration.ofHours(24);
    private static final Duration MAX_FUTURE = Duration.ofHours(1);
    private static final List<String> TARGET_TYPES = List.of("track", "album", "artist");
    private static final Map<String, String> ND_FIELDS = Map.of(
            "track", "nd_song_id",
            "album", "nd_album_id",
            "artist", "nd_artist_id"
    );
    private static final Map<String, String> ND_LISTS = Map.of(
            "track", "song",
            "album", "album",
            "artist", "artist"
    );
    private static final List<String> SUBJECT_STRING_FIELDS = List.of(
            "name", "title", "artist", "artist_ref", "album_ref", "album_title", "cover_url", "cover_small_url"
    );
    private static final Comparator<String> CODEPOINT_ORDER =
            (a, b) -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray());

    public record FavoriteTargetInput(
            String targetType,
            String ref,
            String ndSongId,
            String ndAlbumId,
            String ndArtistId,
            ObjectNode targetData
    ) {
        public String ndId() {
            return switch (targetType) {
                case "track" -> ndSongId;
                case "album" -> ndAlbumId;
                case "artist" -> ndArtistId;
                default -> null;
            };
        }

        public FavoriteTargetInput withTrackIds(String newRef, String newSongId) {
            return new FavoriteTargetInput(targetType, newRef, newSongId, ndAlbumId, ndArtistId, targetData);
        }

        public FavoriteTargetInput withNdId(String newNdId) {
            return switch (targetType) {
                case "track" -> new FavoriteTargetInput(targetType, ref, newNdId, ndAlbumId, ndArtistId, targetData);
                case "album" -> new FavoriteTargetInput(targetType, ref, ndSongId, newNdId, ndArtistId, targetData);
                case "artist" -> new FavoriteTargetInput(targetType, ref, ndSongId, ndAlbumId, newNdId, targetData);
                default -> this;
            };
        }
    }

    public record StarCommandInput(
            List<FavoriteTargetInput> targets,
            String catalogAlbumRef,
            boolean unstar,
            boolean hasRefs,
            List<String> trackRefs,
            String eventId,
            LocalDateTime ts,
            String client,
            String context
    ) {}

    public record FoldedState(
            String targetType,
            String key,
            boolean liked,
            String since,
            String eventId,
            LocalDateTime eventTs,
            LocalDateTime receivedAt,
            String ref,
            String ndId,
            ObjectNode data,
            List<String> aliases,
            boolean mirrorPending
    ) {}

    private record AliasKey(String type, String alias) implements Comparable<AliasKey> {
        @Override
        public int compareTo(AliasKey other) {
            int cmp = CODEPOINT_ORDER.compare(type, other.type);
            return cmp == 0 ? CODEPOINT_ORDER.compare(alias, other.alias) : cmp;
        }
    }

    private static final class AliasUnionFind {
        final Map<AliasKey, AliasKey> parent = new LinkedHashMap<>();

        AliasKey root(AliasKey key) {
            parent.putIfAbsent(key, key);
            AliasKey root = key;
            while (!parent.get(root).equals(root)) root = parent.get(root);
            while (!key.equals(root)) {
                AliasKey next = parent.put(key, root);
                key = next;
            }
            return root;
        }

        void join(String type, Collection<String> aliases) {
            var roots = new TreeSet<AliasKey>();
            for (String alias : aliases) {
                if (alias != null && !alias.isEmpty()) roots.add(root(new AliasKey(type, alias)));
            }
            if (!roots.isEmpty()) {
                AliasKey first = roots.first();
                for (AliasKey r : roots) parent.put(r, first);
            }
        }

        AliasKey keyOf(String type, Collection<String> aliases) {
            var sorted = new TreeSet<String>(CODEPOINT_ORDER);
            sorted.addAll(aliases);
            return root(new AliasKey(type, sorted.first()));
        }
    }

    private final FavoriteStoreService store;
    private final NavidromeSubsonicClient nd;
    private final ObjectMapper mapper;

    public FavoriteService(FavoriteStoreService store, NavidromeSubsonicClient nd, ObjectMapper mapper) {
        this.store = store;
        this.nd = nd;
        this.mapper = mapper;
    }

    public static String decisionId(String operation, String targetType, String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((operation + "\0" + targetType + "\0" + key).getBytes(StandardCharsets.UTF_8));
            return "fav:" + HexFormat.of().formatHex(digest).substring(0, 48);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public ObjectNode subjectData(JsonNode raw) {
        ObjectNode data = mapper.createObjectNode();
        if (raw == null || !raw.isObject()) return data;
        for (String field : SUBJECT_STRING_FIELDS) {
            JsonNode v = raw.path(field);
            if (!v.isMissingNode() && !v.isNull() && truthyValue(v)) {
                String text = v.isTextual() ? v.asText() : v.asText("");
                if (!text.isEmpty()) {
                    data.put(field, text.length() > 512 ? text.substring(0, 512) : text);
                }
            }
        }
        for (String field : List.of("duration", "duration_s")) {
            JsonNode v = raw.path(field);
            if (v.isNumber()) data.set(field, v);
        }
        JsonNode trackRefs = raw.path("track_refs");
        if (trackRefs.isArray()) {
            ArrayNode arr = data.putArray("track_refs");
            int count = 0;
            for (JsonNode item : trackRefs) {
                if (count >= 100) break;
                if (item.isTextual()) {
                    String s = item.asText();
                    arr.add(s.length() > 64 ? s.substring(0, 64) : s);
                    count++;
                }
            }
        }
        return data;
    }

    public static Set<String> targetAliases(FavoriteTargetInput target) {
        Set<String> keys = new TreeSet<>(CODEPOINT_ORDER);
        if (target.ref() != null && !target.ref().isEmpty()) keys.add("ref:" + target.ref());
        String ndId = target.ndId();
        if (ndId != null && !ndId.isEmpty()) keys.add("nd:" + ndId);
        return keys;
    }

    public static LocalDateTime eventTime(LocalDateTime ts, LocalDateTime now) {
        LocalDateTime effectiveNow = now == null ? utcNow() : now;
        LocalDateTime effectiveTs = ts == null ? effectiveNow : ts;
        LocalDateTime cutoff = effectiveNow.minusYears(3);
        if (effectiveTs.isAfter(effectiveNow.plus(MAX_FUTURE)) || effectiveTs.isBefore(cutoff)) {
            return effectiveNow;
        }
        return effectiveTs;
    }

    public SubjectRow remember(FavoriteTargetInput target, Collection<String> extraAliases, LocalDateTime now) {
        String typ = target.targetType();
        Set<String> keys = new TreeSet<>(CODEPOINT_ORDER);
        keys.addAll(targetAliases(target));
        if (extraAliases != null) {
            for (String a : extraAliases) {
                if (a != null && !a.isEmpty()) keys.add(a);
            }
        }
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("Favorite target must have at least one alias");
        }

        List<SubjectRow> subjects = store.loadSubjects(typ);
        List<SubjectRow> matches = new ArrayList<>();
        for (SubjectRow row : subjects) {
            if (row.aliases().stream().anyMatch(keys::contains)) {
                matches.add(row);
            }
        }

        ObjectNode mergedRaw = mapper.createObjectNode();
        for (SubjectRow m : matches) {
            keys.addAll(m.aliases());
            mergedRaw.setAll(m.data());
        }
        if (target.targetData() != null) mergedRaw.setAll(target.targetData());
        ObjectNode cleanData = subjectData(mergedRaw);

        Long keepId = null;
        List<Long> deleteIds = new ArrayList<>();
        String canonicalKey = keys.iterator().next();
        String ref = null;
        String ndId = null;

        if (!matches.isEmpty()) {
            SubjectRow first = matches.getFirst();
            keepId = first.id();
            canonicalKey = first.canonicalKey();
            ref = first.ref();
            ndId = first.ndId();
            for (int i = 1; i < matches.size(); i++) {
                SubjectRow other = matches.get(i);
                if (ref == null) ref = other.ref();
                if (ndId == null) ndId = other.ndId();
                deleteIds.add(other.id());
            }
        }

        if (target.ref() != null && (ref == null || target.ref().startsWith("dz:") || target.ref().startsWith("file:"))) {
            ref = target.ref();
        }
        String targetNdId = target.ndId();
        boolean hasExtra = extraAliases != null && !extraAliases.isEmpty();
        if (targetNdId != null && !targetNdId.isEmpty() && (ndId == null || target.ref() != null || hasExtra)) {
            ndId = targetNdId;
        }

        return store.saveMergedSubject(
                keepId,
                deleteIds,
                typ,
                canonicalKey,
                ref,
                ndId,
                new ArrayList<>(keys),
                cleanData,
                now == null ? utcNow() : now
        );
    }

    public Map<String, FoldedState> snapshot(long userId, LocalDateTime now) {
        LocalDateTime effectiveNow = now == null ? utcNow() : now;
        ArrayNode events = store.loadEventsForFold(userId, effectiveNow);
        ArrayNode subjects = store.loadSubjectsForFold();

        List<TrackPair> partial = new ArrayList<>();
        Map<String, JsonNode> eventsById = new HashMap<>();
        for (JsonNode ev : events) {
            eventsById.put(ev.path("event_id").asText(), ev);
            if ("track".equals(ev.path("target_type").asText("track"))) {
                String ref = nullableText(ev, "ref");
                String song = nullableText(ev, "nd_song_id");
                if (ref == null || song == null) {
                    partial.add(new TrackPair(ref, song));
                }
            }
        }

        if (!partial.isEmpty()) {
            Map<String, TrackPair> completed = store.primeTrackLinks(partial);
            for (TrackPair pair : completed.values()) {
                ObjectNode synthetic = mapper.createObjectNode();
                synthetic.put("target_type", "track");
                synthetic.put("canonical_key", "ref:" + pair.ref());
                synthetic.put("ref", pair.ref());
                synthetic.put("nd_id", pair.ndSongId());
                ArrayNode aliases = synthetic.putArray("aliases");
                aliases.add("ref:" + pair.ref());
                aliases.add("nd:" + pair.ndSongId());
                synthetic.putObject("data");
                subjects.add(synthetic);
            }
        }

        ArrayNode folded = FavoriteJournal.fold(events, subjects, effectiveNow);
        Map<String, FoldedState> out = new LinkedHashMap<>();
        for (JsonNode st : folded) {
            String targetType = st.path("target_type").asText();
            String key = st.path("key").asText();
            String eventId = st.path("event_id").asText();
            JsonNode sourceEvent = eventsById.get(eventId);
            LocalDateTime eventTs = sourceEvent != null
                    ? FavoriteStoreService.parseTimestamp(sourceEvent.path("ts").asText())
                    : FavoriteStoreService.parseTimestamp(st.path("since").asText(null));
            LocalDateTime receivedAt = FavoriteStoreService.parseTimestamp(st.path("received_at").asText());
            boolean mirrorPending = sourceEvent != null && sourceEvent.path("mirror_pending").asBoolean(false);
            List<String> aliases = new ArrayList<>();
            st.path("aliases").forEach(a -> aliases.add(a.asText()));
            ObjectNode data = st.path("data").isObject()
                    ? (ObjectNode) st.path("data")
                    : mapper.createObjectNode();

            out.put(targetType + "\0" + key, new FoldedState(
                    targetType,
                    key,
                    st.path("liked").asBoolean(),
                    nullableText(st, "since"),
                    eventId,
                    eventTs,
                    receivedAt,
                    nullableText(st, "ref"),
                    nullableText(st, "nd_id"),
                    data,
                    aliases,
                    mirrorPending
            ));
        }
        return out;
    }

    public String record(
            long userId,
            FavoriteTargetInput target,
            boolean liked,
            String operation,
            LocalDateTime ts,
            String client,
            String context,
            String revertsEventId,
            boolean mirrorPending,
            boolean normalize,
            String explicitEventId,
            LocalDateTime now
    ) {
        LocalDateTime effectiveNow = now == null ? utcNow() : now;
        FavoriteTargetInput resolved = target;
        if ("track".equals(resolved.targetType())) {
            TrackPair pair = store.completeTrackIds(resolved.ref(), resolved.ndSongId());
            resolved = resolved.withTrackIds(pair.ref(), pair.ndSongId());
        }
        SubjectRow row = remember(resolved, List.of(), effectiveNow);
        String op = operation != null ? operation : UUID.randomUUID().toString().replace("-", "");
        String eid = explicitEventId != null
                ? explicitEventId
                : decisionId(op, resolved.targetType(), row.canonicalKey());
        LocalDateTime effectiveTs = normalize
                ? eventTime(ts != null ? ts : effectiveNow, effectiveNow)
                : (ts != null ? ts : effectiveNow);

        store.insertEventIfAbsent(new EventInput(
                userId,
                eid,
                effectiveTs,
                effectiveNow,
                liked ? "like" : "unlike",
                resolved.targetType(),
                resolved.ref(),
                resolved.ndSongId(),
                resolved.ndAlbumId(),
                resolved.ndArtistId(),
                client == null || client.isBlank() ? "hub" : client,
                context,
                revertsEventId,
                mirrorPending,
                resolved.targetData()
        ));
        return eid;
    }

    public List<String> command(
            UserCredentials user,
            List<FavoriteTargetInput> targets,
            boolean liked,
            String operation,
            LocalDateTime ts,
            String client,
            String context
    ) {
        return command(user, targets, liked, operation, ts, client, context, utcNow());
    }

    List<String> command(
            UserCredentials user,
            List<FavoriteTargetInput> targets,
            boolean liked,
            String operation,
            LocalDateTime ts,
            String client,
            String context,
            LocalDateTime now
    ) {
        String op = operation != null ? operation : UUID.randomUUID().toString().replace("-", "");
        List<String> eventIds = new ArrayList<>();

        for (String typ : TARGET_TYPES) {
            List<FavoriteTargetInput> group = new ArrayList<>();
            List<String> groupEventIds = new ArrayList<>();
            for (FavoriteTargetInput t : targets) {
                if (!typ.equals(t.targetType())) continue;
                String minAlias = new TreeSet<>(CODEPOINT_ORDER) {{
                    addAll(targetAliases(t));
                }}.first();
                String eid = targets.size() == 1 && operation != null
                        ? operation
                        : decisionId(op, typ, minAlias);
                FavoriteTargetInput completed = t;
                if ("track".equals(typ)) {
                    TrackPair pair = store.completeTrackIds(t.ref(), t.ndSongId());
                    completed = t.withTrackIds(pair.ref(), pair.ndSongId());
                }
                group.add(completed);
                groupEventIds.add(eid);
            }

            List<FavoriteTargetInput> active = new ArrayList<>();
            List<String> activeIds = new ArrayList<>();
            for (int i = 0; i < group.size(); i++) {
                FavoriteTargetInput target = group.get(i);
                String eid = groupEventIds.get(i);
                SubjectRow subject = remember(target, List.of(), now);
                if ((target.ndId() == null || target.ndId().isEmpty()) && subject.ndId() != null) {
                    target = target.withNdId(subject.ndId());
                }
                if (store.eventExists(user.id(), eid)) {
                    eventIds.add(eid);
                    continue;
                }
                LocalDateTime at = eventTime(ts != null ? ts : now, now);
                Map<String, FoldedState> states = snapshot(user.id(), now);
                FoldedState current = findMatchingState(states.values(), typ, target.ref(), target.ndId());
                if (current != null && current.eventTs() != null && current.eventTs().isAfter(at)) {
                    eventIds.add(record(
                            user.id(), target, liked, op, at, client, context,
                            null, false, true, eid, now
                    ));
                    continue;
                }
                active.add(target);
                activeIds.add(eid);
            }

            for (int start = 0; start < active.size(); start += 200) {
                int end = Math.min(start + 200, active.size());
                List<FavoriteTargetInput> chunk = active.subList(start, end);
                List<String> chunkIds = activeIds.subList(start, end);
                Set<String> distinctNdIds = new LinkedHashSet<>();
                for (FavoriteTargetInput t : chunk) {
                    if (t.ndId() != null && !t.ndId().isEmpty()) distinctNdIds.add(t.ndId());
                }
                if (!distinctNdIds.isEmpty()) {
                    if (liked) nd.star(user, typ, new ArrayList<>(distinctNdIds));
                    else nd.unstar(user, typ, new ArrayList<>(distinctNdIds));
                }
                for (int i = 0; i < chunk.size(); i++) {
                    FavoriteTargetInput target = chunk.get(i);
                    String eid = chunkIds.get(i);
                    boolean mirrorPending = target.ndId() == null || target.ndId().isEmpty();
                    eventIds.add(record(
                            user.id(), target, liked, op, ts, client, context,
                            null, mirrorPending, true, eid, now
                    ));
                    if (!liked && "track".equals(typ) && target.ref() != null) {
                        store.clearPendingLikeRefs(user.id(), List.of(target.ref()));
                    }
                }
            }
        }
        return eventIds;
    }

    public int reconcile(UserCredentials user, JsonNode body, LocalDateTime now) {
        LocalDateTime effectiveNow = now == null ? utcNow() : now;
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("incomplete starred2 snapshot");
        }
        for (String listField : ND_LISTS.values()) {
            JsonNode fieldNode = body.get(listField);
            if (fieldNode != null && !fieldNode.isArray()) {
                throw new IllegalArgumentException("incomplete starred2 snapshot");
            }
        }

        Map<String, FoldedState> before = snapshot(user.id(), effectiveNow);
        Set<TypeKey> provenance = store.importedTargets(user.id());
        List<SubjectRow> subjects = store.loadSubjects(null);
        AliasUnionFind index = new AliasUnionFind();
        for (SubjectRow subject : subjects) {
            index.join(subject.targetType(), subject.aliases());
        }
        for (FoldedState st : before.values()) {
            index.join(st.targetType(), st.aliases());
        }

        Set<AliasKey> verifiedRefs = new HashSet<>();
        for (SubjectRow s : subjects) {
            if (s.ref() != null && s.ndId() != null) {
                verifiedRefs.add(new AliasKey(s.targetType(), "ref:" + s.ref()));
            }
        }
        Set<String> legacyTypes = new HashSet<>();
        for (TypeKey tk : provenance) {
            if (!"track".equals(tk.targetType()) && tk.key().startsWith("ref:")) {
                AliasKey probe = index.root(new AliasKey(tk.targetType(), tk.key()));
                boolean verified = verifiedRefs.stream().anyMatch(v -> index.root(v).equals(probe));
                if (!verified) legacyTypes.add(tk.targetType());
            }
        }
        Set<AliasKey> imported = new HashSet<>();
        for (TypeKey tk : provenance) {
            imported.add(index.root(new AliasKey(tk.targetType(), tk.key())));
        }

        Map<AliasKey, FavoriteTargetInput> have = new LinkedHashMap<>();
        Map<AliasKey, LocalDateTime> dates = new LinkedHashMap<>();
        for (var entry : ND_LISTS.entrySet()) {
            String typ = entry.getKey();
            JsonNode arr = body.path(entry.getValue());
            if (!arr.isArray()) continue;
            for (JsonNode obj : arr) {
                String objId = nullableText(obj, "id");
                if (!obj.isObject() || objId == null) {
                    throw new IllegalArgumentException("incomplete starred2 object");
                }
                ObjectNode td = mapper.createObjectNode();
                for (String k : List.of("name", "artist", "title", "duration")) {
                    if (obj.has(k) && !obj.get(k).isNull()) td.set(k, obj.get(k));
                }
                FavoriteTargetInput target = switch (typ) {
                    case "track" -> new FavoriteTargetInput("track", null, objId, null, null, td);
                    case "album" -> new FavoriteTargetInput("album", null, null, objId, null, td);
                    case "artist" -> new FavoriteTargetInput("artist", null, null, null, objId, td);
                    default -> throw new IllegalStateException();
                };
                AliasKey key = index.keyOf(typ, targetAliases(target));
                have.put(key, target);
                dates.put(key, FavoriteStoreService.parseTimestamp(nullableText(obj, "starred")));
                remember(target, List.of(), effectiveNow);
            }
        }

        Map<AliasKey, FoldedState> beforeByKey = new LinkedHashMap<>();
        for (FoldedState st : before.values()) {
            beforeByKey.put(new AliasKey(st.targetType(), st.key()), st);
        }

        TreeSet<AliasKey> allKeys = new TreeSet<>();
        allKeys.addAll(beforeByKey.keySet());
        allKeys.addAll(have.keySet());

        int changed = 0;
        for (AliasKey key : allKeys) {
            FoldedState state = beforeByKey.get(key);
            FavoriteTargetInput target = have.get(key);
            if (state != null && state.mirrorPending()) {
                if (state.ndId() != null) {
                    if (state.liked()) nd.star(user, state.targetType(), List.of(state.ndId()));
                    else nd.unstar(user, state.targetType(), List.of(state.ndId()));
                    store.clearMirrorPending(user.id(), state.eventId());
                }
                continue;
            }
            if (state != null && state.receivedAt() != null
                    && Duration.between(state.receivedAt(), effectiveNow).compareTo(GRACE) < 0) {
                continue;
            }
            if (target != null && state == null && (imported.contains(key) || legacyTypes.contains(key.type()))) {
                continue;
            }
            if (state == null && target != null) {
                LocalDateTime dt = dates.get(key);
                LocalDateTime at = (dt != null && !dt.isAfter(effectiveNow)) ? dt : effectiveNow;
                record(user.id(), target, true, "ndbaseline:" + pythonTupleRepr(key), at, "navidrome",
                        "favorite:bootstrap", null, false, false, null, effectiveNow);
                changed++;
            } else if (state != null && (target != null) != state.liked() && state.ndId() != null) {
                LocalDateTime dt = target != null ? dates.get(key) : effectiveNow;
                if (target != null && (dt == null || state.eventTs() == null || !dt.isAfter(state.eventTs()))) {
                    continue;
                }
                LocalDateTime at = (dt != null && dt.isAfter(state.eventTs()) && !dt.isAfter(effectiveNow))
                        ? dt : effectiveNow;
                FavoriteTargetInput recTarget = target != null ? target : targetOf(state);
                record(user.id(), recTarget, target != null,
                        "ndsync:" + state.eventId() + ":" + (target != null ? 1 : 0),
                        at, "navidrome", "favorite:reconcile", null, false, false, null, effectiveNow);
                changed++;
            }
        }
        store.recordSync(user.id(), effectiveNow);
        return changed;
    }

    public ObjectNode starred(UserCredentials user) {
        JsonNode body = nd.getStarred2(user);
        Map<String, FoldedState> states = snapshot(user.id(), utcNow());

        ArrayNode subjects = mapper.createArrayNode();
        AliasUnionFind index = new AliasUnionFind();
        for (SubjectRow s : store.loadSubjects(null)) {
            index.join(s.targetType(), s.aliases());
        }
        for (FoldedState st : states.values()) {
            index.join(st.targetType(), st.aliases());
            ObjectNode item = mapper.createObjectNode();
            item.put("target_type", st.targetType());
            item.put("key", st.key());
            putNullable(item, "ref", st.ref());
            putNullable(item, "nd_id", st.ndId());
            item.put("liked", st.liked());
            putNullable(item, "liked_since", st.since());
            item.set("target_data", st.data());
            item.put("event_id", st.eventId());
            ArrayNode aliases = item.putArray("aliases");
            st.aliases().forEach(aliases::add);
            item.put("provenance", "own");
            subjects.add(item);
        }

        Set<AliasKey> stateKeys = new HashSet<>();
        for (FoldedState st : states.values()) {
            stateKeys.add(new AliasKey(st.targetType(), st.key()));
        }

        Set<AliasKey> imported = new HashSet<>();
        for (TypeKey tk : store.importedTargets(user.id())) {
            imported.add(index.root(new AliasKey(tk.targetType(), tk.key())));
        }

        for (var entry : ND_LISTS.entrySet()) {
            String typ = entry.getKey();
            for (JsonNode obj : body.path(entry.getValue())) {
                String id = nullableText(obj, "id");
                if (id == null) continue;
                AliasKey key = index.root(new AliasKey(typ, "nd:" + id));
                if (imported.contains(key) && !stateKeys.contains(key)) {
                    ObjectNode item = mapper.createObjectNode();
                    item.put("target_type", typ);
                    item.put("key", key.alias());
                    item.put("nd_id", id);
                    item.put("liked", true);
                    item.putArray("aliases").add("nd:" + id);
                    item.put("provenance", "import");
                    subjects.add(item);
                }
            }
        }

        Set<String> refs = new TreeSet<>(CODEPOINT_ORDER);
        List<String> pendingRefs = store.pendingLikeRefs(user.id());
        for (String ref : pendingRefs) {
            refs.add(ref);
            AliasKey key = index.root(new AliasKey("track", "ref:" + ref));
            if (!stateKeys.contains(key)) {
                ObjectNode item = mapper.createObjectNode();
                item.put("target_type", "track");
                item.put("key", key.alias());
                item.put("ref", ref);
                item.putNull("nd_id");
                item.put("liked", true);
                item.putArray("aliases").add("ref:" + ref);
                item.put("provenance", "import");
                subjects.add(item);
            }
        }
        for (FoldedState st : states.values()) {
            if ("track".equals(st.targetType()) && st.liked() && st.ref() != null && st.ndId() == null) {
                refs.add(st.ref());
            }
        }

        ObjectNode out = mapper.createObjectNode();
        ArrayNode songIds = out.putArray("song_ids");
        for (JsonNode x : body.path("song")) {
            String id = nullableText(x, "id");
            if (id != null) songIds.add(id);
        }
        ArrayNode albumIds = out.putArray("album_ids");
        for (JsonNode x : body.path("album")) {
            String id = nullableText(x, "id");
            if (id != null) albumIds.add(id);
        }
        ArrayNode artistIds = out.putArray("artist_ids");
        for (JsonNode x : body.path("artist")) {
            String id = nullableText(x, "id");
            if (id != null) artistIds.add(id);
        }
        out.set("subjects", subjects);
        ArrayNode refsArr = out.putArray("refs");
        refs.forEach(refsArr::add);
        return out;
    }

    public ObjectNode star(UserCredentials user, StarCommandInput input) {
        if (input.hasRefs() && !input.unstar()) {
            throw new HubApiException(HttpStatus.BAD_REQUEST,
                    "Чтобы отметить трек каталога, поставьте его в загрузку с ♥");
        }
        List<FavoriteTargetInput> targets = new ArrayList<>(input.targets());
        boolean duplicateUnlike = input.unstar()
                && input.eventId() != null
                && targets.size() == 1
                && store.eventExists(user.id(), input.eventId());

        if (input.catalogAlbumRef() != null && !input.catalogAlbumRef().isBlank()) {
            String[] parts = input.catalogAlbumRef().split(":", 2);
            String src = parts[0];
            String id = parts.length > 1 ? parts[1] : "";
            String songId = "dz".equals(src) ? store.findSongForDeezerAlbum(id).orElse(null) : null;
            if (songId == null) {
                throw new HubApiException(HttpStatus.CONFLICT,
                        "Этого альбома ещё нет в библиотеке — сначала скачайте его");
            }
            JsonNode song = nd.getSong(user, songId);
            String albumId = nullableText(song, "albumId");
            if (albumId == null) {
                throw new HubApiException(HttpStatus.CONFLICT, "Альбом ещё не появился в Navidrome");
            }
            ObjectNode td = mapper.createObjectNode();
            if (song.has("artist") && !song.get("artist").isNull()) td.set("artist", song.get("artist"));
            targets.add(new FavoriteTargetInput("album", input.catalogAlbumRef(), null, albumId, null, td));
        }

        List<String> eventIds = command(
                user, targets, !input.unstar(), input.eventId(),
                input.ts(), input.client(), input.context(), utcNow()
        );

        if (input.unstar() && input.eventId() != null) {
            Map<String, FoldedState> states = snapshot(user.id(), utcNow());
            for (FavoriteTargetInput t : targets) {
                if (!"track".equals(t.targetType()) || t.ref() == null) continue;
                FoldedState st = states.values().stream()
                        .filter(x -> "track".equals(x.targetType()) && t.ref().equals(x.ref()))
                        .findFirst().orElse(null);
                if (st != null && !st.liked()) {
                    store.clearPendingLikeRefs(user.id(), List.of(t.ref()));
                    if (duplicateUnlike && st.ndId() != null) {
                        nd.unstar(user, "track", List.of(st.ndId()));
                    }
                }
            }
        }

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        ArrayNode ids = out.putArray("event_ids");
        eventIds.forEach(ids::add);
        return out;
    }

    public void enrichPendingSubjects(UserCredentials user) {
        for (SubjectRow row : store.loadPendingAlbumArtistSubjects()) {
            try {
                String ndId = null;
                if ("album".equals(row.targetType()) && row.ref() != null) {
                    String[] parts = row.ref().split(":", 2);
                    if (parts.length == 2 && "dz".equals(parts[0])) {
                        String song = store.findSongForDeezerAlbum(parts[1]).orElse(null);
                        if (song != null) {
                            ndId = nullableText(nd.getSong(user, song), "albumId");
                        }
                    }
                } else if ("artist".equals(row.targetType())) {
                    String name = nullableText(row.data(), "name");
                    if (name != null) {
                        String normTarget = normalizeSimpleName(name);
                        JsonNode found = nd.searchArtists(user, name, 5);
                        List<String> matches = new ArrayList<>();
                        for (JsonNode a : found) {
                            String aName = nullableText(a, "name");
                            String aId = nullableText(a, "id");
                            if (aName != null && aId != null && normalizeSimpleName(aName).equals(normTarget)) {
                                matches.add(aId);
                            }
                        }
                        if (matches.size() == 1) ndId = matches.getFirst();
                    }
                }
                if (ndId != null) {
                    FavoriteTargetInput t = switch (row.targetType()) {
                        case "album" -> new FavoriteTargetInput("album", row.ref(), null, ndId, null, row.data());
                        case "artist" -> new FavoriteTargetInput("artist", row.ref(), null, null, ndId, row.data());
                        default -> null;
                    };
                    if (t != null) remember(t, List.of(), utcNow());
                }
            } catch (RuntimeException ignored) {
                // Deferred until library objects finish scanning.
            }
        }
    }

    private static FoldedState findMatchingState(Collection<FoldedState> states, String type, String ref, String ndId) {
        for (FoldedState st : states) {
            if (!type.equals(st.targetType())) continue;
            if ((ref != null && ref.equals(st.ref())) || (ndId != null && ndId.equals(st.ndId()))) {
                return st;
            }
        }
        return null;
    }

    private static FavoriteTargetInput targetOf(FoldedState st) {
        return switch (st.targetType()) {
            case "track" -> new FavoriteTargetInput("track", st.ref(), st.ndId(), null, null, st.data());
            case "album" -> new FavoriteTargetInput("album", st.ref(), null, st.ndId(), null, st.data());
            case "artist" -> new FavoriteTargetInput("artist", st.ref(), null, null, st.ndId(), st.data());
            default -> throw new IllegalArgumentException(st.targetType());
        };
    }

    private String normalizeSimpleName(String value) {
        return nd.casefold(value).replaceAll("[^\\p{L}\\p{Nd}]+", " ").strip();
    }

    private static String pythonTupleRepr(AliasKey key) {
        return "('" + key.type() + "', '" + key.alias() + "')";
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static String nullableText(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        JsonNode val = node.path(field);
        return val.isMissingNode() || val.isNull() || val.asText().isEmpty() ? null : val.asText();
    }

    private static boolean truthyValue(JsonNode v) {
        if (v.isBoolean()) return v.asBoolean();
        if (v.isNumber()) return v.asDouble() != 0;
        return !v.asText("").isEmpty();
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null || value.isEmpty()) node.putNull(field);
        else node.put(field, value);
    }
}
