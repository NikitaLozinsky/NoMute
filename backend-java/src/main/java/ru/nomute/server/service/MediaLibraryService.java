package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Projects Navidrome reads using live Hub-owned metadata; never opens or copies the Hub database. */
@Service
public class MediaLibraryService {
    private final NavidromeSubsonicClient nd;
    private final HubSessionService sessions;
    private final ObjectMapper mapper;
    private final NoMuteProperties props;
    private final FavoriteService favorites;
    private final FavoriteStoreService favoriteStore;

    public MediaLibraryService(
            NavidromeSubsonicClient nd,
            HubSessionService sessions,
            ObjectMapper mapper,
            NoMuteProperties props,
            FavoriteService favorites,
            FavoriteStoreService favoriteStore
    ) {
        this.nd = nd;
        this.sessions = sessions;
        this.mapper = mapper;
        this.props = props;
        this.favorites = favorites;
        this.favoriteStore = favoriteStore;
    }

    public ObjectNode album(HttpServletRequest request, String id) {
        var user = sessions.requireUser(request);
        JsonNode a = nd.call(user, "getAlbum", Map.of("id", id)).path("album");
        if (a.path("id").asText("").isEmpty()) throw new HubApiException(HttpStatus.NOT_FOUND, "Альбом не найден");
        ObjectNode out = nd.albumOut(a);
        JsonNode tracks = resolveTrackMeta(request, a.path("song"));
        out.set("tracks", songs(a.path("song"), tracks));
        return out;
    }

    public ArrayNode playlists(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        JsonNode items;
        try {
            items = nd.call(user, "getPlaylists", Map.of()).path("playlists").path("playlist");
        } catch (HubApiException ex) {
            // Standalone Hub's list route uses the generic error handler, unlike the playlist page.
            throw new HubApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Внутренняя ошибка сервера");
        }
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode p : items) {
            JsonNode owner = p.path("owner");
            if (owner.isMissingNode() || owner.isNull() || user.username().equals(owner.asText())) out.add(playlistOut(p));
        }
        return out;
    }

    public ObjectNode playlist(HttpServletRequest request, String id) {
        var user = sessions.requireUser(request);
        JsonNode p = nd.call(user, "getPlaylist", Map.of("id", id), "Плейлист не найден").path("playlist");
        if (p.path("id").asText("").isEmpty()) throw new HubApiException(HttpStatus.NOT_FOUND, "Плейлист не найден");
        ObjectNode out = playlistOut(p);
        JsonNode tracks = resolveTrackMeta(request, p.path("entry"));
        out.set("tracks", songs(p.path("entry"), tracks));
        return out;
    }

    public ObjectNode createPlaylist(HttpServletRequest request, byte[] body) {
        var user = sessions.requireUser(request);
        String rawName = props.localAuthEnabled()
                ? parsePlaylistCreateName(body)
                : sessions.playlistInput(request, "create", body).path("name").asText();
        String name = stripPlaylistName(rawName);
        if (name.isEmpty()) throw new HubApiException(HttpStatus.BAD_REQUEST, "Введите название");
        try {
            JsonNode playlist = nd.command(user, "createPlaylist", Map.of("name", name), "Плейлист не найден").path("playlist");
            if (!playlist.path("id").isTextual()) throw new HubApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Внутренняя ошибка сервера");
            return playlistOut(playlist);
        } catch (HubApiException ex) {
            throw new HubApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Внутренняя ошибка сервера");
        }
    }

    public Map<String, Object> addPlaylistTracks(HttpServletRequest request, String id, byte[] body) {
        var user = sessions.requireUser(request);
        List<String> ids;
        if (props.localAuthEnabled() && props.localFavoritesEnabled()) {
            ids = resolveLocalPlaylistAddIds(body);
        } else {
            JsonNode input = sessions.playlistInput(request, "add", body);
            ids = new ArrayList<>();
            input.path("song_ids").forEach(x -> ids.add(x.asText()));
        }
        if (ids.isEmpty()) throw new HubApiException(HttpStatus.BAD_REQUEST, "Эти треки ещё не появились в Navidrome");
        try {
            nd.command(user, "updatePlaylist", Map.of("playlistId", id, "songIdToAdd", ids), "Плейлист не найден");
        } catch (HubApiException ex) {
            throw new HubApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Внутренняя ошибка сервера");
        }
        return Map.of("ok", true, "added", ids.size());
    }

    public Map<String, Boolean> removePlaylistTracks(HttpServletRequest request, String id, byte[] body) {
        var user = sessions.requireUser(request);
        var indexes = new java.util.TreeSet<java.math.BigInteger>();
        if (props.localAuthEnabled()) {
            indexes.addAll(parsePlaylistRemoveIndexes(body));
        } else {
            JsonNode input = sessions.playlistInput(request, "remove", body);
            input.path("indexes").forEach(x -> indexes.add(x.bigIntegerValue()));
        }
        nd.command(user, "updatePlaylist", Map.of("playlistId", id, "songIndexToRemove", indexes), "Плейлист не найден");
        return Map.of("ok", true);
    }

    public Map<String, Boolean> deletePlaylist(HttpServletRequest request, String id) {
        var user = sessions.requireUser(request);
        nd.command(user, "deletePlaylist", Map.of("id", id), "Плейлист не найден");
        return Map.of("ok", true);
    }

    private static String stripPlaylistName(String value) {
        int start = 0, end = value.length();
        while (start < end && playlistSpace(value.codePointAt(start))) start += Character.charCount(value.codePointAt(start));
        while (end > start && playlistSpace(value.codePointBefore(end))) end -= Character.charCount(value.codePointBefore(end));
        return value.substring(start, end);
    }

    private static boolean playlistSpace(int cp) { return cp == 0x85 || Character.isWhitespace(cp) || Character.isSpaceChar(cp); }

    private ObjectNode playlistOut(JsonNode p) {
        ObjectNode out = mapper.createObjectNode();
        out.put("id", p.path("id").asText());
        out.put("name", p.path("name").asText(""));
        out.put("song_count", p.path("songCount").asInt());
        out.put("duration_s", p.path("duration").asInt());
        out.set("cover_art", nullable(p.path("coverArt")));
        return out;
    }

    public ObjectNode liked(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        JsonNode body = nd.call(user, "getStarred2", Map.of()).path("starred2");
        if (!body.isObject()) throw new HubApiException(HttpStatus.BAD_GATEWAY, "Navidrome: Incomplete getStarred2 response");
        JsonNode context;
        ArrayNode localStates = null;
        if (props.localFavoritesEnabled()) {
            localStates = localStatesArray(user.id());
            context = props.localAuthEnabled()
                    ? localLikedContext(body.path("song"), user.id(), localStates)
                    : tryHubLibraryContext(request, body.path("song"), user.id());
        } else {
            context = sessions.libraryContext(request, body.path("song"), true);
        }
        JsonNode statesNode = localStates != null ? localStates : context.path("states");
        Map<String, JsonNode> decisions = new HashMap<>();
        for (JsonNode state : statesNode) {
            for (JsonNode alias : state.path("aliases")) {
                decisions.put(state.path("target_type").asText() + ":" + alias.asText(), state);
            }
        }
        List<RankedSong> ranked = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        ArrayNode mapped = songs(body.path("song"), context.path("tracks"));
        int index = 0;
        for (JsonNode raw : body.path("song")) {
            if (raw.path("id").asText("").isEmpty()) continue;
            ObjectNode song = (ObjectNode) mapped.get(index++);
            JsonNode state = state(decisions, "track", song.path("ref").asText(), song.path("nd_song_id").asText());
            if (state != null && !state.path("liked").asBoolean()) continue;
            seen.add("ref:" + song.path("ref").asText());
            seen.add("nd:" + song.path("nd_song_id").asText());
            if (state != null) state.path("aliases").forEach(x -> seen.add(x.asText()));
            ranked.add(new RankedSong(time(state == null ? raw.path("starred") : state.path("since")), song));
        }
        Map<String, JsonNode> pending = new LinkedHashMap<>();
        for (JsonNode item : context.path("pending")) {
            String ref = item.path("ref").asText();
            if (state(decisions, "track", ref, null) == null) pending.putIfAbsent(ref, item);
        }
        for (JsonNode state : statesNode) {
            if (!"track".equals(state.path("target_type").asText()) || !state.path("liked").asBoolean()) continue;
            String ref = state.path("ref").asText("");
            if (ref.isEmpty() && !state.path("nd_id").asText("").isEmpty()) ref = "nd:" + state.path("nd_id").asText();
            if (!ref.isEmpty()) pending.put(ref, state);
        }
        JsonNode cached = context.path("cached");
        for (var entry : pending.entrySet()) {
            String ref = entry.getKey();
            JsonNode item = entry.getValue();
            Set<String> aliases = new HashSet<>();
            aliases.add("ref:" + ref);
            item.path("aliases").forEach(x -> aliases.add(x.asText()));
            String ndId = item.path("nd_id").asText("");
            if (!ndId.isEmpty()) aliases.add("nd:" + ndId);
            if (aliases.stream().anyMatch(seen::contains)) continue;
            ObjectNode meta = mapper.createObjectNode();
            merge(meta, cached.path("listen:" + ref));
            merge(meta, cached.path("mix:track:" + ref));
            if (ref.startsWith("dz:")) merge(meta, cached.path("dz:track:" + ref.substring(3)));
            merge(meta, item.path("data"));
            int colon = ref.indexOf(':');
            if (colon < 0 || colon == ref.length() - 1 || !Set.of("dz", "hm", "mb", "nd", "file").contains(ref.substring(0, colon))) continue;
            ObjectNode song = emptySong(ref);
            song.put("title", textOr(meta, "title", ref));
            song.put("artist", textOr(meta, "artist", ""));
            copy(song, meta, "album_title", "artist_ref", "album_ref", "cover_url", "cover_small_url");
            JsonNode duration = meta.path("duration_s");
            song.set("duration_s", truthy(duration) ? duration : nullable(meta.path("duration")));
            song.put("nd_song_id", ndId.isEmpty() ? null : ndId);
            song.put("owned", !ndId.isEmpty());
            LocalDateTime since = time(item.path("since"));
            ranked.add(new RankedSong(since == null ? time(meta.path("liked_at")) : since, song));
            seen.addAll(aliases);
        }
        ranked.sort(Comparator.comparing(RankedSong::since, Comparator.nullsLast(Comparator.reverseOrder())));
        ObjectNode out = mapper.createObjectNode();
        ArrayNode resultSongs = out.putArray("songs");
        ranked.forEach(pair -> resultSongs.add(pair.song()));
        List<JsonNode> albums = new ArrayList<>();
        body.path("album").forEach(albums::add);
        albums.sort(Comparator.comparing((JsonNode a) -> a.path("starred").asText("")).reversed());
        ArrayNode resultAlbums = out.putArray("albums");
        for (JsonNode a : albums) if (visible(decisions, "album", a)) resultAlbums.add(nd.albumOut(a));
        ArrayNode resultArtists = out.putArray("artists");
        for (JsonNode a : body.path("artist")) if (visible(decisions, "artist", a)) resultArtists.add(mapper.valueToTree(nd.artistOut(a)));
        return out;
    }

    private record RankedSong(LocalDateTime since, ObjectNode song) {}

    private static JsonNode state(Map<String, JsonNode> decisions, String type, String ref, String id) {
        JsonNode result = decisions.get(type + ":ref:" + ref);
        return result != null ? result : decisions.get(type + ":nd:" + id);
    }

    private static boolean visible(Map<String, JsonNode> decisions, String type, JsonNode obj) {
        JsonNode state = state(decisions, type, null, obj.path("id").asText());
        return state == null || state.path("liked").asBoolean();
    }

    ArrayNode songs(JsonNode raw, JsonNode tracks) {
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode x : raw) {
            String id = x.path("id").asText("");
            if (id.isEmpty()) continue;
            JsonNode t = tracks.path(id);
            String dz = t.path("deezer_track_id").asText("");
            ObjectNode song = emptySong(dz.isEmpty() ? "nd:" + id : "dz:" + dz);
            song.put("title", textOr(x, "title", ""));
            String artist = textOr(x, "artist", "");
            song.put("artist", artist);
            ArrayNode names = song.putArray("artists");
            for (JsonNode a : x.path("artists")) if (truthy(a.path("name"))) names.add(a.path("name").asText());
            if (names.isEmpty() && !artist.isEmpty()) names.add(artist);
            song.set("album_title", nullable(x.path("album")));
            song.set("album_artist", nullable(x.path("displayAlbumArtist")));
            song.set("duration_s", nullable(x.path("duration")));
            song.set("track_no", nullable(x.path("track")));
            song.set("disc_no", nullable(x.path("discNumber")));
            JsonNode isrc = x.path("isrc");
            song.set("isrc", nullable(isrc.isArray() ? isrc.path(0) : isrc));
            song.set("explicit", nullable(t.path("explicit")));
            String cover = x.path("coverArt").asText("");
            song.put("cover_url", cover.isEmpty() ? null : NavidromeSubsonicClient.coverUrl(cover, 1000));
            song.put("cover_small_url", cover.isEmpty() ? null : NavidromeSubsonicClient.coverUrl(cover, 300));
            song.put("owned", true);
            song.set("library_track_id", nullable(t.path("id")));
            song.put("nd_song_id", id);
            song.set("nd_album_id", nullable(x.path("albumId")));
            song.set("nd_artist_id", nullable(x.path("artistId")));
            out.add(song);
        }
        return out;
    }

    private ObjectNode emptySong(String ref) {
        ObjectNode song = mapper.createObjectNode();
        song.put("ref", ref);
        song.put("source", ref.substring(0, ref.indexOf(':')));
        song.put("id", ref.substring(ref.indexOf(':') + 1));
        song.putArray("artists");
        for (String field : List.of("artist_ref", "album_ref", "album_title", "album_artist", "duration_s", "track_no",
                "disc_no", "isrc", "explicit", "release_date", "cover_url", "cover_small_url", "preview_url", "rank",
                "library_track_id", "nd_song_id", "nd_album_id", "nd_artist_id")) song.putNull(field);
        for (String field : List.of("owned", "downloading", "star_pending")) song.put(field, false);
        return song;
    }

    private JsonNode nullable(JsonNode value) { return value.isMissingNode() ? mapper.nullNode() : value; }
    private void copy(ObjectNode out, JsonNode source, String... fields) {
        for (String field : fields) out.set(field, nullable(source.path(field)));
    }
    private static void merge(ObjectNode out, JsonNode source) { if (source.isObject()) out.setAll((ObjectNode) source); }
    private static boolean truthy(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) return false;
        if (value.isNumber()) return value.asDouble() != 0;
        if (value.isBoolean()) return value.asBoolean();
        return !value.asText("").isEmpty();
    }
    private static String textOr(JsonNode node, String field, String fallback) {
        return truthy(node.path(field)) ? node.path(field).asText() : fallback;
    }
    private static LocalDateTime time(JsonNode node) {
        if (!node.isTextual()) return null;
        String text = node.asText().replace(' ', 'T');
        try { return OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(); }
        catch (DateTimeParseException ignored) {
            try { return LocalDateTime.parse(text); }
            catch (DateTimeParseException ignoredAgain) {
                try { return LocalDate.parse(text).atStartOfDay(); }
                catch (DateTimeParseException invalid) { return null; }
            }
        }
    }

    private String parsePlaylistCreateName(byte[] body) {
        try {
            JsonNode root = FavoriteInputParser.parseObject(mapper, body);
            List<Map<String, Object>> errors = new ArrayList<>();
            JsonNode nameNode = root.get("name");
            if (nameNode == null) {
                errors.add(FavoriteInputParser.error("missing", List.of("body", "name"), "Field required"));
            } else if (!nameNode.isTextual()) {
                errors.add(FavoriteInputParser.error("string_type", List.of("body", "name"), "Input should be a valid string"));
            }
            if (!errors.isEmpty()) throw new FavoriteInputParser.ValidationFailure(errors);
            return nameNode.asText();
        } catch (FavoriteInputParser.ValidationFailure ex) {
            throw new HubSessionService.InvalidPlaylistInput(mapper.valueToTree(ex.detail));
        }
    }

    private List<String> resolveLocalPlaylistAddIds(byte[] body) {
        try {
            JsonNode root = FavoriteInputParser.parseObject(mapper, body);
            List<Map<String, Object>> errors = new ArrayList<>();
            List<String> songIds = FavoriteInputParser.stringList(root, "song_ids", errors);
            List<Long> libraryTrackIds = new ArrayList<>();
            JsonNode libNode = root.get("library_track_ids");
            if (libNode != null && !libNode.isNull()) {
                if (!libNode.isArray()) {
                    errors.add(FavoriteInputParser.error("list_type", List.of("body", "library_track_ids"), "Input should be a valid list"));
                } else {
                    for (int i = 0; i < libNode.size(); i++) {
                        JsonNode item = libNode.get(i);
                        if (!item.isIntegralNumber()) {
                            errors.add(FavoriteInputParser.error("int_parsing", List.of("body", "library_track_ids", i), "Input should be a valid integer"));
                        } else {
                            libraryTrackIds.add(item.asLong());
                        }
                    }
                }
            }
            if (!errors.isEmpty()) throw new FavoriteInputParser.ValidationFailure(errors);

            List<String> out = new ArrayList<>(songIds);
            Map<Long, String> resolved = favoriteStore.resolveLibraryTrackIds(libraryTrackIds);
            for (Long trackId : libraryTrackIds) {
                String songId = resolved.get(trackId);
                if (songId != null && !songId.isBlank()) out.add(songId);
            }
            return out;
        } catch (FavoriteInputParser.ValidationFailure ex) {
            throw new HubSessionService.InvalidPlaylistInput(mapper.valueToTree(ex.detail));
        }
    }

    private List<java.math.BigInteger> parsePlaylistRemoveIndexes(byte[] body) {
        try {
            JsonNode root = FavoriteInputParser.parseObject(mapper, body);
            List<Map<String, Object>> errors = new ArrayList<>();
            JsonNode idxNode = root.get("indexes");
            List<java.math.BigInteger> out = new ArrayList<>();
            if (idxNode == null) {
                errors.add(FavoriteInputParser.error("missing", List.of("body", "indexes"), "Field required"));
            } else if (!idxNode.isArray()) {
                errors.add(FavoriteInputParser.error("list_type", List.of("body", "indexes"), "Input should be a valid list"));
            } else {
                if (idxNode.isEmpty()) {
                    errors.add(FavoriteInputParser.error("too_short", List.of("body", "indexes"), "List should have at least 1 item"));
                } else if (idxNode.size() > 500) {
                    errors.add(FavoriteInputParser.error("too_long", List.of("body", "indexes"), "List should have at most 500 items"));
                }
                for (int i = 0; i < idxNode.size(); i++) {
                    JsonNode item = idxNode.get(i);
                    if (!item.isIntegralNumber()) {
                        errors.add(FavoriteInputParser.error("int_parsing", List.of("body", "indexes", i), "Input should be a valid integer"));
                    } else {
                        out.add(item.bigIntegerValue());
                    }
                }
            }
            if (!errors.isEmpty()) throw new FavoriteInputParser.ValidationFailure(errors);
            return out;
        } catch (FavoriteInputParser.ValidationFailure ex) {
            throw new HubSessionService.InvalidPlaylistInput(mapper.valueToTree(ex.detail));
        }
    }

    private ArrayNode localStatesArray(long userId) {
        ArrayNode arr = mapper.createArrayNode();
        for (FavoriteService.FoldedState st : favorites.snapshot(userId, null).values()) {
            ObjectNode node = mapper.createObjectNode();
            node.put("target_type", st.targetType());
            node.put("liked", st.liked());
            if (st.since() != null) node.put("since", st.since());
            else node.putNull("since");
            if (st.ref() != null) node.put("ref", st.ref());
            else node.putNull("ref");
            if (st.ndId() != null) node.put("nd_id", st.ndId());
            else node.putNull("nd_id");
            node.set("data", st.data());
            ArrayNode aliases = node.putArray("aliases");
            st.aliases().forEach(aliases::add);
            arr.add(node);
        }
        return arr;
    }

    private JsonNode resolveTrackMeta(HttpServletRequest request, JsonNode songs) {
        if (props.localAuthEnabled() && props.localFavoritesEnabled()) {
            return favoriteStore.resolveTrackMetaBySongIds(songs);
        }
        return sessions.libraryContext(request, songs, false).path("tracks");
    }

    private ObjectNode localLikedContext(JsonNode songs, long userId, ArrayNode localStates) {
        ObjectNode out = mapper.createObjectNode();
        out.set("tracks", favoriteStore.resolveTrackMetaBySongIds(songs));
        Set<String> cacheRefs = new java.util.LinkedHashSet<>();
        ArrayNode pending = out.putArray("pending");
        for (String ref : favoriteStore.pendingLikeRefs(userId)) {
            ObjectNode item = pending.addObject();
            item.put("ref", ref);
            item.putObject("data");
            cacheRefs.add(ref);
        }
        for (JsonNode st : localStates) {
            if ("track".equals(st.path("target_type").asText()) && st.path("liked").asBoolean()) {
                String ref = st.path("ref").asText("");
                if (ref.isEmpty() && !st.path("nd_id").asText("").isEmpty()) ref = "nd:" + st.path("nd_id").asText();
                if (!ref.isEmpty()) cacheRefs.add(ref);
            }
        }
        Set<String> cacheKeys = new java.util.LinkedHashSet<>();
        for (String ref : cacheRefs) {
            cacheKeys.add("listen:" + ref);
            cacheKeys.add("mix:track:" + ref);
            if (ref.startsWith("dz:") && ref.length() > 3) cacheKeys.add("dz:track:" + ref.substring(3));
        }
        out.set("cached", favoriteStore.loadCatalogCache(cacheKeys));
        return out;
    }

    private ObjectNode tryHubLibraryContext(HttpServletRequest request, JsonNode songs, long userId) {
        try {
            JsonNode ctx = sessions.libraryContext(request, songs, true);
            if (ctx.isObject()) return (ObjectNode) ctx;
        } catch (HubApiException ex) {
            if (ex.status() == HttpStatus.UNAUTHORIZED) throw ex;
        }
        // Fallback when Hub sidecar is unreachable in local-favorites cutover mode:
        // populate local track metadata/links and pending import refs without failing the liked page.
        ObjectNode fallback = mapper.createObjectNode();
        fallback.set("tracks", favoriteStore.resolveTrackMetaBySongIds(songs));
        ArrayNode pending = fallback.putArray("pending");
        for (String ref : favoriteStore.pendingLikeRefs(userId)) {
            ObjectNode item = pending.addObject();
            item.put("ref", ref);
            item.putObject("data");
        }
        fallback.putObject("cached");
        return fallback;
    }
}
