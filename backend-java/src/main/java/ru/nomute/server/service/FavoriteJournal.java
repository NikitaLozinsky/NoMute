package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;

/** Pure counterpart of Hub favorites.fold. Persistence and transport never participate in causal resolution. */
public final class FavoriteJournal {
    private FavoriteJournal() {}
    private record Identity(long user, String event) {}
    private record Key(String type, String alias) implements Comparable<Key> {
        public int compareTo(Key other) {
            int byType = ORDER.compare(type, other.type);
            return byType == 0 ? ORDER.compare(alias, other.alias) : byType;
        }
    }
    private static final Map<String, String> ND = Map.of("track", "nd_song_id", "album", "nd_album_id", "artist", "nd_artist_id");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Comparator<String> ORDER = (a, b) -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray());

    private static final class Aliases {
        final Map<Key, Key> parent = new LinkedHashMap<>();
        Key root(Key key) {
            parent.putIfAbsent(key, key);
            Key root = key;
            while (!parent.get(root).equals(root)) root = parent.get(root);
            while (!key.equals(root)) {
                Key next = parent.put(key, root);
                key = next;
            }
            return root;
        }
        void join(String type, Collection<String> aliases) {
            var roots = new TreeSet<Key>();
            aliases.forEach(alias -> roots.add(root(new Key(type, alias))));
            if (!roots.isEmpty()) roots.forEach(key -> parent.put(key, roots.first()));
        }
        Key key(JsonNode event) {
            var aliases = aliases(event);
            if (aliases.isEmpty()) throw new IllegalArgumentException("Favorite event must identify its subject");
            return root(new Key(type(event), aliases.first()));
        }
    }

    public static ArrayNode fold(JsonNode events, JsonNode subjects, LocalDateTime now) {
        var byId = new LinkedHashMap<Identity, JsonNode>();
        for (JsonNode event : events) {
            if (Set.of("like", "unlike").contains(event.path("kind").asText())
                    && (now == null || !time(event, "ts").isAfter(now))) byId.put(identity(event), event);
        }
        var index = new Aliases();
        for (JsonNode subject : subjects) index.join(type(subject), strings(subject.path("aliases")));
        byId.values().forEach(event -> index.join(type(event), aliases(event)));
        var parents = new HashMap<Identity, Identity>();
        byId.forEach((id, event) -> {
            Identity parent = new Identity(id.user, text(event, "reverts_event_id"));
            if (parent.event != null && byId.containsKey(parent) && index.key(event).equals(index.key(byId.get(parent)))) {
                parents.put(id, parent);
            }
        });
        // Iterative traversal: client-supplied cycles and arbitrarily long compensation chains are inert/safe.
        var roots = new HashMap<Identity, Identity>();
        for (Identity start : byId.keySet()) {
            var path = new ArrayList<Identity>();
            var visiting = new HashSet<Identity>();
            Identity key = start;
            while (!roots.containsKey(key) && visiting.add(key)) {
                path.add(key);
                if (text(byId.get(key), "reverts_event_id") == null) {
                    roots.put(key, key);
                    break;
                }
                if (!parents.containsKey(key)) {
                    roots.put(key, null);
                    break;
                }
                key = parents.get(key);
            }
            Identity root = roots.get(key);
            path.forEach(id -> roots.put(id, root));
        }
        var remaining = new HashMap<Identity, Integer>();
        roots.forEach((key, root) -> { if (root != null) remaining.put(key, 0); });
        parents.forEach((child, parent) -> {
            if (remaining.containsKey(child)) remaining.merge(parent, 1, Integer::sum);
        });
        var queue = new ArrayDeque<Identity>();
        remaining.forEach((key, count) -> { if (count == 0) queue.add(key); });
        var active = new HashSet<Identity>();
        var blocked = new HashSet<Identity>();
        while (!queue.isEmpty()) {
            Identity key = queue.remove();
            if (!blocked.contains(key)) active.add(key);
            Identity parent = parents.get(key);
            if (parent != null) {
                if (active.contains(key)) blocked.add(parent);
                if (remaining.merge(parent, -1, Integer::sum) == 0) queue.add(parent);
            }
        }
        var ordered = new ArrayList<>(byId.values());
        ordered.sort(Comparator.comparing((JsonNode e) -> time(e, "ts"))
                .thenComparing(e -> time(e, "received_at")).thenComparingLong(e -> e.path("id").asLong())
                .thenComparing(e -> e.path("event_id").asText(), ORDER));
        record UserSubject(long user, Key key) {}
        var lastKind = new HashMap<UserSubject, String>();
        var series = new HashMap<UserSubject, Identity>();
        var redundant = new HashSet<Identity>();
        for (JsonNode event : ordered) {
            Identity id = identity(event);
            var key = new UserSubject(id.user, index.key(event));
            String reverts = text(event, "reverts_event_id");
            if (reverts != null) {
                var parent = new Identity(id.user, reverts);
                if (parent.equals(roots.get(id)) && parent.equals(series.get(key))) {
                    lastKind.remove(key);
                    series.remove(key);
                }
                continue;
            }
            String kind = event.path("kind").asText();
            if (kind.equals(lastKind.get(key))) redundant.add(id);
            else series.put(key, id);
            lastKind.put(key, kind);
        }
        var arrivals = new HashMap<Key, LocalDateTime>();
        for (JsonNode event : byId.values()) {
            Identity id = identity(event);
            if (redundant.contains(id) || (text(event, "reverts_event_id") != null
                    && (roots.get(id) == null || redundant.contains(roots.get(id))))) continue;
            arrivals.merge(index.key(event), time(event, "received_at"), (a, b) -> a.isAfter(b) ? a : b);
        }
        var out = new LinkedHashMap<Key, ObjectNode>();
        for (JsonNode event : ordered) {
            Identity id = identity(event);
            if (text(event, "reverts_event_id") != null || !active.contains(id) || redundant.contains(id)) continue;
            Key key = index.key(event);
            ObjectNode prev = out.get(key);
            boolean liked = "like".equals(event.path("kind").asText());
            ObjectNode state = state(key, event, liked, arrivals.get(key));
            if (text(event, "ref") == null && prev != null) state.set("ref", prev.path("ref"));
            if (text(event, ND.get(key.type)) == null && prev != null) state.set("nd_id", prev.path("nd_id"));
            ObjectNode data = JSON.createObjectNode();
            if (prev != null) merge(data, prev.path("data"));
            merge(data, event.path("target_data"));
            state.set("data", data);
            out.put(key, state);
        }
        for (JsonNode event : ordered.reversed()) {
            Key key = index.key(event);
            if (!out.containsKey(key) && text(event, "reverts_event_id") == null && !redundant.contains(identity(event))) {
                out.put(key, state(key, event, false, arrivals.get(key)));
            }
        }
        for (JsonNode subject : subjects) {
            var aliases = new TreeSet<String>(ORDER);
            aliases.addAll(strings(subject.path("aliases")));
            if (aliases.isEmpty()) continue;
            ObjectNode state = out.get(index.root(new Key(type(subject), aliases.first())));
            if (state == null) continue;
            for (String field : List.of("ref", "nd_id")) if (text(subject, field) != null) state.set(field, subject.path(field));
            ObjectNode data = JSON.createObjectNode();
            merge(data, subject.path("data"));
            merge(data, state.path("data"));
            state.set("data", data);
        }
        out.forEach((key, state) -> {
            ArrayNode aliases = state.putArray("aliases");
            index.parent.keySet().stream().filter(k -> k.type.equals(key.type) && index.root(k).equals(key))
                    .map(Key::alias).sorted(ORDER).forEach(aliases::add);
        });
        ArrayNode result = JSON.createArrayNode();
        out.values().forEach(result::add);
        return result;
    }

    private static ObjectNode state(Key key, JsonNode event, boolean liked, LocalDateTime received) {
        ObjectNode out = JSON.createObjectNode();
        out.put("target_type", key.type);
        out.put("key", key.alias);
        out.put("liked", liked);
        out.put("since", liked ? iso(time(event, "ts")) : null);
        out.put("event_id", text(event, "event_id"));
        out.put("received_at", iso(received));
        out.put("ref", text(event, "ref"));
        out.put("nd_id", text(event, ND.get(key.type)));
        out.set("data", event.has("target_data") ? event.get("target_data").deepCopy() : JSON.nullNode());
        return out;
    }

    private static String iso(LocalDateTime value) {
        return value.format(value.getNano() == 0 ? java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME
                : java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS"));
    }

    private static Identity identity(JsonNode event) { return new Identity(event.path("user_id").asLong(), text(event, "event_id")); }
    private static String type(JsonNode node) { String type = text(node, "target_type"); return type == null ? "track" : type; }
    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() || value.asText().isEmpty() ? null : value.asText();
    }
    private static SortedSet<String> aliases(JsonNode event) {
        var keys = new TreeSet<String>(ORDER);
        String ref = text(event, "ref"), nd = text(event, ND.get(type(event)));
        if (ref != null) keys.add("ref:" + ref);
        if (nd != null) keys.add("nd:" + nd);
        return keys;
    }
    private static List<String> strings(JsonNode node) {
        var values = new ArrayList<String>();
        node.forEach(value -> values.add(value.asText()));
        return values;
    }
    private static void merge(ObjectNode target, JsonNode data) { if (data.isObject()) target.setAll((ObjectNode) data); }
    private static LocalDateTime time(JsonNode node, String field) {
        String value = node.path(field).asText().replace(' ', 'T');
        try { return OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(); }
        catch (DateTimeParseException ex) { return LocalDateTime.parse(value); }
    }
}
