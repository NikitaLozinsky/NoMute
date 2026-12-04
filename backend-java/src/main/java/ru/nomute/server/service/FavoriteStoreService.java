package ru.nomute.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.nomute.server.config.NoMuteProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * SQLite-backed persistence for typed favorite events, verified subject aliases,
 * and idempotent read-only import from an existing Python Hub SQLite database.
 */
@Service
public class FavoriteStoreService {

    private static final DateTimeFormatter ISO_MICRO = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS");

    public record SubjectRow(
            long id,
            String targetType,
            String canonicalKey,
            String ref,
            String ndId,
            List<String> aliases,
            ObjectNode data,
            String enrichedAt
    ) {}

    public record EventInput(
            long userId,
            String eventId,
            LocalDateTime ts,
            LocalDateTime receivedAt,
            String kind,
            String targetType,
            String ref,
            String ndSongId,
            String ndAlbumId,
            String ndArtistId,
            String client,
            String context,
            String revertsEventId,
            boolean mirrorPending,
            ObjectNode targetData
    ) {}

    public record TrackPair(String ref, String ndSongId) {}
    public record TypeKey(String targetType, String key) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final NoMuteProperties props;

    public FavoriteStoreService(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            NoMuteProperties props
    ) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.props = props;
    }

    @PostConstruct
    public void init() {
        jdbc.execute("PRAGMA journal_mode=WAL");
        jdbc.execute("PRAGMA busy_timeout=10000");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_subjects (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    target_type TEXT NOT NULL,
                    canonical_key TEXT NOT NULL,
                    ref TEXT,
                    nd_id TEXT,
                    aliases_json TEXT NOT NULL DEFAULT '[]',
                    data_json TEXT NOT NULL DEFAULT '{}',
                    enriched_at TEXT NOT NULL,
                    UNIQUE(target_type, canonical_key)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_subjects_type_ref ON favorite_subjects(target_type, ref)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_subjects_type_nd ON favorite_subjects(target_type, nd_id)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    event_id TEXT NOT NULL,
                    ts TEXT NOT NULL,
                    received_at TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    target_type TEXT NOT NULL DEFAULT 'track',
                    ref TEXT,
                    nd_song_id TEXT,
                    nd_album_id TEXT,
                    nd_artist_id TEXT,
                    client TEXT NOT NULL DEFAULT 'hub',
                    context TEXT,
                    reverts_event_id TEXT,
                    mirror_pending INTEGER NOT NULL DEFAULT 0,
                    target_data_json TEXT,
                    UNIQUE(user_id, event_id)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_events_user_target_ts ON favorite_events(user_id, target_type, ts, id)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_sync (
                    user_id INTEGER PRIMARY KEY,
                    favorites_synced_at TEXT,
                    favorites_bootstrapped_at TEXT
                )
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_track_links (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ref TEXT,
                    nd_song_id TEXT NOT NULL,
                    deezer_album_id TEXT,
                    UNIQUE(ref, nd_song_id)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_track_links_ref ON favorite_track_links(ref)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_track_links_song ON favorite_track_links(nd_song_id)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_track_links_dz_album ON favorite_track_links(deezer_album_id)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_import_provenance (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    target_type TEXT NOT NULL,
                    target_key TEXT NOT NULL,
                    ref TEXT,
                    pending_like INTEGER NOT NULL DEFAULT 0,
                    UNIQUE(user_id, target_type, target_key)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_import_prov_user ON favorite_import_provenance(user_id, target_type, pending_like)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_library_tracks (
                    track_id INTEGER PRIMARY KEY,
                    nd_song_id TEXT NOT NULL,
                    deezer_track_id TEXT,
                    explicit INTEGER
                )
                """);
        ensureLibraryTrackColumns();
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_fav_lib_tracks_song_id ON favorite_library_tracks(nd_song_id)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS fav_migrations (
                    id TEXT PRIMARY KEY,
                    completed_at TEXT NOT NULL
                )
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS favorite_catalog_cache (
                    cache_key TEXT PRIMARY KEY,
                    payload_json TEXT NOT NULL
                )
                """);

        if (props.localFavoritesEnabled() && !props.hubDbPath().isBlank()) {
            Path p = Path.of(props.hubDbPath());
            Boolean done = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM fav_migrations WHERE id='hub-favorites-v1')", Boolean.class);
            if (!Boolean.TRUE.equals(done)) {
                if (!Files.isRegularFile(p)) {
                    throw new IllegalStateException("Hub favorites import source does not exist: " + p);
                }
                migrateFromHubDb(p);
                jdbc.update("INSERT OR IGNORE INTO fav_migrations VALUES ('hub-favorites-v1', ?)",
                        iso(LocalDateTime.now(ZoneOffset.UTC)));
            }
            Boolean cacheDone = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM fav_migrations WHERE id='hub-fav-cache-v1')", Boolean.class);
            if (!Boolean.TRUE.equals(cacheDone)) {
                if (!Files.isRegularFile(p)) {
                    throw new IllegalStateException("Hub favorites import source does not exist: " + p);
                }
                migrateCatalogCacheFromHubDb(p);
                jdbc.update("INSERT OR IGNORE INTO fav_migrations VALUES ('hub-fav-cache-v1', ?)",
                        iso(LocalDateTime.now(ZoneOffset.UTC)));
            }
        }
    }

    /**
     * Safely imports existing favorite subjects, like/unlike events, sync state, and track/import provenance
     * from a Python Hub SQLite database opened strictly read-only. Idempotent across restarts.
     */
    @Transactional
    public MigrationSummary migrateFromHubDb(Path sourcePath) {
        if (sourcePath == null || !Files.isRegularFile(sourcePath)) {
            return new MigrationSummary(0, 0, 0);
        }
        String url = "jdbc:sqlite:file:" + sourcePath.toAbsolutePath().normalize() + "?mode=ro";
        int subjectsCopied = 0;
        int eventsCopied = 0;
        int syncCopied = 0;

        try (Connection conn = DriverManager.getConnection(url)) {
            if (tableExists(conn, "favorite_subjects")) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT target_type, canonical_key, ref, nd_id, aliases, data, enriched_at FROM favorite_subjects")) {
                    while (rs.next()) {
                        String enrichedAt = normalizeTimestampOrNow(rs.getString("enriched_at"));
                        int rows = jdbc.update("""
                                INSERT OR IGNORE INTO favorite_subjects
                                (target_type, canonical_key, ref, nd_id, aliases_json, data_json, enriched_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                                """,
                                rs.getString("target_type"),
                                rs.getString("canonical_key"),
                                rs.getString("ref"),
                                rs.getString("nd_id"),
                                nonBlankJson(rs.getString("aliases"), "[]"),
                                nonBlankJson(rs.getString("data"), "{}"),
                                enrichedAt
                        );
                        subjectsCopied += rows;
                    }
                }
            }

            if (tableExists(conn, "play_events")) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("""
                             SELECT user_id, event_id, ts, received_at, kind, target_type, ref,
                                    nd_song_id, nd_album_id, nd_artist_id, client, context,
                                    reverts_event_id, mirror_pending, target_data
                             FROM play_events
                             WHERE kind IN ('like', 'unlike')
                             ORDER BY id ASC
                             """)) {
                    while (rs.next()) {
                        String ts = normalizeTimestampOrNow(rs.getString("ts"));
                        String receivedAt = normalizeTimestampOrNow(rs.getString("received_at"));
                        String targetType = rs.getString("target_type");
                        if (targetType == null || targetType.isBlank()) targetType = "track";
                        String client = rs.getString("client");
                        if (client == null || client.isBlank()) client = "hub";
                        int rows = jdbc.update("""
                                INSERT OR IGNORE INTO favorite_events
                                (user_id, event_id, ts, received_at, kind, target_type, ref,
                                 nd_song_id, nd_album_id, nd_artist_id, client, context,
                                 reverts_event_id, mirror_pending, target_data_json)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """,
                                rs.getLong("user_id"),
                                rs.getString("event_id"),
                                ts,
                                receivedAt,
                                rs.getString("kind"),
                                targetType,
                                rs.getString("ref"),
                                rs.getString("nd_song_id"),
                                rs.getString("nd_album_id"),
                                rs.getString("nd_artist_id"),
                                client,
                                rs.getString("context"),
                                rs.getString("reverts_event_id"),
                                rs.getInt("mirror_pending"),
                                rs.getString("target_data")
                        );
                        eventsCopied += rows;
                    }
                }
            }

            if (tableExists(conn, "navidrome_sync")) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT user_id, favorites_synced_at, favorites_bootstrapped_at FROM navidrome_sync")) {
                    while (rs.next()) {
                        String synced = normalizeNullableTimestamp(rs.getString("favorites_synced_at"));
                        String boot = normalizeNullableTimestamp(rs.getString("favorites_bootstrapped_at"));
                        int rows = jdbc.update("""
                                INSERT OR IGNORE INTO favorite_sync (user_id, favorites_synced_at, favorites_bootstrapped_at)
                                VALUES (?, ?, ?)
                                """,
                                rs.getLong("user_id"), synced, boot);
                        syncCopied += rows;
                    }
                }
            }

            if (tableExists(conn, "tracks")) {
                String albumJoin = tableExists(conn, "albums")
                        ? "LEFT JOIN albums a ON a.id = t.album_id"
                        : "";
                String albumCol = tableExists(conn, "albums") ? "a.deezer_album_id" : "NULL";
                String explicitCol = columnExists(conn, "tracks", "explicit") ? "t.explicit" : "NULL";
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT t.id AS track_id, t.nd_song_id, t.deezer_track_id, " + explicitCol + " AS explicit, " + albumCol + " AS dz_album " +
                             "FROM tracks t " + albumJoin + " WHERE t.nd_song_id IS NOT NULL ORDER BY t.id DESC")) {
                    while (rs.next()) {
                        long trackId = rs.getLong("track_id");
                        String songId = rs.getString("nd_song_id");
                        String dzTrack = rs.getString("deezer_track_id");
                        Object expRaw = rs.getObject("explicit");
                        Boolean explicit = expRaw == null ? null : (expRaw instanceof Boolean b ? b : ((Number) expRaw).intValue() != 0);
                        String dzAlbum = rs.getString("dz_album");
                        upsertLibraryTrack(trackId, songId, dzTrack, explicit);
                        String ref = dzTrack != null && !dzTrack.isBlank() ? "dz:" + dzTrack : null;
                        if (ref != null || (dzAlbum != null && !dzAlbum.isBlank())) {
                            upsertTrackLink(ref, songId, dzAlbum);
                        }
                    }
                }
                if (tableExists(conn, "download_items")) {
                    try (Statement st = conn.createStatement();
                         ResultSet rs = st.executeQuery("""
                                 SELECT json_extract(d.query_json, '$.meta.track_ref') AS track_ref, t.nd_song_id
                                 FROM download_items d
                                 JOIN tracks t ON t.id = d.track_id
                                 WHERE t.nd_song_id IS NOT NULL
                                   AND json_extract(d.query_json, '$.meta.track_ref') IS NOT NULL
                                 ORDER BY d.id DESC
                                 """)) {
                        while (rs.next()) {
                            upsertTrackLink(rs.getString("track_ref"), rs.getString("nd_song_id"), null);
                        }
                    }
                }
                if (tableExists(conn, "import_items")) {
                    try (Statement st = conn.createStatement();
                         ResultSet rs = st.executeQuery("""
                                 SELECT i.ref AS track_ref, t.nd_song_id
                                 FROM import_items i
                                 JOIN tracks t ON t.id = i.track_id
                                 WHERE t.nd_song_id IS NOT NULL AND i.ref IS NOT NULL
                                 ORDER BY i.id DESC
                                 """)) {
                        while (rs.next()) {
                            upsertTrackLink(rs.getString("track_ref"), rs.getString("nd_song_id"), null);
                        }
                    }
                }
            }

            if (tableExists(conn, "imports")) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT id, user_id, status, options_json FROM imports")) {
                    while (rs.next()) {
                        long userId = rs.getLong("user_id");
                        JsonNode opts = parseJson(rs.getString("options_json"));
                        recordOptionProvenance(userId, "track", opts.path("liked"));
                        recordOptionProvenance(userId, "album", opts.path("liked_album_ids"));
                        recordOptionProvenance(userId, "artist", opts.path("liked_artist_ids"));
                    }
                }
                if (tableExists(conn, "import_collections") && tableExists(conn, "import_items")) {
                    try (Statement st = conn.createStatement();
                         ResultSet rs = st.executeQuery("""
                                 SELECT imp.user_id, imp.status AS import_status, ic.kind, ii.ref, ii.status AS item_status
                                 FROM import_items ii
                                 JOIN import_collections ic ON ic.id = ii.collection_id
                                 JOIN imports imp ON imp.id = ii.import_id
                                 WHERE ic.selected = 1
                                   AND ic.kind IN ('likes', 'albums', 'artists')
                                   AND ii.ref IS NOT NULL
                                 """)) {
                        while (rs.next()) {
                            long userId = rs.getLong("user_id");
                            String kind = rs.getString("kind");
                            String ref = rs.getString("ref");
                            String impStatus = rs.getString("import_status");
                            String itemStatus = rs.getString("item_status");
                            String targetType = switch (kind) {
                                case "likes" -> "track";
                                case "albums" -> "album";
                                case "artists" -> "artist";
                                default -> "track";
                            };
                            boolean pendingLike = "likes".equals(kind)
                                    && ("running".equals(impStatus) || "done".equals(impStatus))
                                    && ("waiting".equals(itemStatus) || "queued".equals(itemStatus));
                            recordImportProvenance(userId, targetType, "ref:" + ref, ref, pendingLike);
                        }
                    }
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to migrate favorites from Hub DB: " + sourcePath, ex);
        }

        return new MigrationSummary(subjectsCopied, eventsCopied, syncCopied);
    }

    @Transactional
    public int migrateCatalogCacheFromHubDb(Path sourcePath) {
        if (sourcePath == null || !Files.isRegularFile(sourcePath)) return 0;
        String url = "jdbc:sqlite:file:" + sourcePath.toAbsolutePath().normalize() + "?mode=ro";
        int copied = 0;
        try (Connection conn = DriverManager.getConnection(url)) {
            if (!tableExists(conn, "catalog_cache")) return 0;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT key, payload_json FROM catalog_cache WHERE key LIKE 'listen:%' OR key LIKE 'mix:track:%' OR key LIKE 'dz:track:%'")) {
                while (rs.next()) {
                    String key = rs.getString("key");
                    JsonNode raw = parseJson(rs.getString("payload_json"));
                    JsonNode v = raw.path("v");
                    if (!v.isObject()) continue;
                    copied += jdbc.update(
                            "INSERT OR IGNORE INTO favorite_catalog_cache (cache_key, payload_json) VALUES (?, ?)",
                            key,
                            writeJson(v)
                    );
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to migrate catalog_cache from Hub DB: " + sourcePath, ex);
        }
        return copied;
    }

    public static boolean isRelevantCatalogCacheKey(String key) {
        return key != null && (key.startsWith("listen:") || key.startsWith("mix:track:") || key.startsWith("dz:track:"));
    }

    @Transactional
    public void upsertCatalogCache(Map<String, JsonNode> entries) {
        if (entries == null || entries.isEmpty()) return;
        for (var entry : entries.entrySet()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (!isRelevantCatalogCacheKey(key) || value == null || !value.isObject()) continue;
            jdbc.update("""
                    INSERT INTO favorite_catalog_cache (cache_key, payload_json)
                    VALUES (?, ?)
                    ON CONFLICT(cache_key) DO UPDATE SET payload_json = excluded.payload_json
                    """,
                    key,
                    writeJson(value)
            );
        }
    }

    public ObjectNode loadCatalogCache(Set<String> keys) {
        ObjectNode out = mapper.createObjectNode();
        if (keys == null || keys.isEmpty()) return out;
        List<String> distinct = keys.stream().filter(FavoriteStoreService::isRelevantCatalogCacheKey).distinct().toList();
        for (int start = 0; start < distinct.size(); start += 500) {
            List<String> chunk = distinct.subList(start, Math.min(start + 500, distinct.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            jdbc.query(
                    "SELECT cache_key, payload_json FROM favorite_catalog_cache WHERE cache_key IN (" + placeholders + ")",
                    rs -> {
                        JsonNode node = parseJson(rs.getString("payload_json"));
                        if (node.isObject()) out.set(rs.getString("cache_key"), node);
                    },
                    chunk.toArray()
            );
        }
        return out;
    }

    public record MigrationSummary(int subjectsCopied, int eventsCopied, int syncCopied) {}

    public void upsertLibraryTrack(long trackId, String ndSongId) {
        upsertLibraryTrack(trackId, ndSongId, null, null);
    }

    public void upsertLibraryTrack(long trackId, String ndSongId, String deezerTrackId, Boolean explicit) {
        if (trackId <= 0 || ndSongId == null || ndSongId.isBlank()) return;
        String cleanDz = (deezerTrackId == null || deezerTrackId.isBlank()) ? null : deezerTrackId;
        Integer explicitInt = explicit == null ? null : (explicit ? 1 : 0);
        jdbc.update("""
                INSERT INTO favorite_library_tracks (track_id, nd_song_id, deezer_track_id, explicit)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(track_id) DO UPDATE SET
                    nd_song_id = excluded.nd_song_id,
                    deezer_track_id = COALESCE(excluded.deezer_track_id, favorite_library_tracks.deezer_track_id),
                    explicit = COALESCE(excluded.explicit, favorite_library_tracks.explicit)
                """, trackId, ndSongId, cleanDz, explicitInt);
    }

    public ObjectNode resolveTrackMetaBySongIds(JsonNode songs) {
        ObjectNode out = mapper.createObjectNode();
        if (songs == null || !songs.isArray() || songs.isEmpty()) return out;
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode song : songs) {
            String songId = song.path("id").asText("");
            if (!songId.isEmpty()) ids.add(songId);
        }
        if (ids.isEmpty()) return out;

        List<String> distinct = new ArrayList<>(ids);
        for (int start = 0; start < distinct.size(); start += 500) {
            List<String> chunk = distinct.subList(start, Math.min(start + 500, distinct.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            jdbc.query(
                    "SELECT track_id, nd_song_id, deezer_track_id, explicit FROM favorite_library_tracks WHERE nd_song_id IN (" + placeholders + ") ORDER BY track_id ASC",
                    rs -> {
                        String songId = rs.getString("nd_song_id");
                        ObjectNode tr = out.putObject(songId);
                        tr.put("id", rs.getLong("track_id"));
                        putNullable(tr, "deezer_track_id", rs.getString("deezer_track_id"));
                        Object exp = rs.getObject("explicit");
                        if (exp == null) tr.putNull("explicit");
                        else tr.put("explicit", ((Number) exp).intValue() != 0);
                    },
                    chunk.toArray()
            );
            jdbc.query(
                    "SELECT nd_song_id, ref FROM favorite_track_links WHERE nd_song_id IN (" + placeholders + ") AND ref LIKE 'dz:%' ORDER BY id ASC",
                    rs -> {
                        String songId = rs.getString("nd_song_id");
                        String ref = rs.getString("ref");
                        if (ref == null || ref.length() <= 3) return;
                        ObjectNode tr = out.path(songId).isObject() ? (ObjectNode) out.get(songId) : null;
                        if (tr == null) {
                            tr = out.putObject(songId);
                            tr.putNull("id");
                            tr.put("deezer_track_id", ref.substring(3));
                            tr.putNull("explicit");
                        } else if (tr.path("deezer_track_id").isNull()) {
                            tr.put("deezer_track_id", ref.substring(3));
                        }
                    },
                    chunk.toArray()
            );
        }
        return out;
    }

    public Map<Long, String> resolveLibraryTrackIds(List<Long> trackIds) {
        Map<Long, String> byId = new LinkedHashMap<>();
        if (trackIds == null || trackIds.isEmpty()) return byId;
        List<Long> distinct = trackIds.stream().distinct().toList();
        for (int start = 0; start < distinct.size(); start += 500) {
            List<Long> chunk = distinct.subList(start, Math.min(start + 500, distinct.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            jdbc.query(
                    "SELECT track_id, nd_song_id FROM favorite_library_tracks WHERE track_id IN (" + placeholders + ")",
                    rs -> {
                        byId.put(rs.getLong("track_id"), rs.getString("nd_song_id"));
                    },
                    chunk.toArray()
            );
        }
        return byId;
    }

    public void upsertTrackLink(String ref, String ndSongId, String deezerAlbumId) {
        if (ndSongId == null || ndSongId.isBlank()) return;
        jdbc.update("""
                INSERT INTO favorite_track_links (ref, nd_song_id, deezer_album_id)
                VALUES (?, ?, ?)
                ON CONFLICT(ref, nd_song_id) DO UPDATE SET
                    deezer_album_id = COALESCE(favorite_track_links.deezer_album_id, excluded.deezer_album_id)
                """,
                ref, ndSongId, deezerAlbumId);
    }

    public void recordImportProvenance(long userId, String targetType, String targetKey, String ref, boolean pendingLike) {
        jdbc.update("""
                INSERT INTO favorite_import_provenance (user_id, target_type, target_key, ref, pending_like)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(user_id, target_type, target_key) DO UPDATE SET
                    ref = COALESCE(excluded.ref, favorite_import_provenance.ref),
                    pending_like = MAX(favorite_import_provenance.pending_like, excluded.pending_like)
                """,
                userId, targetType, targetKey, ref, pendingLike ? 1 : 0);
    }

    private void recordOptionProvenance(long userId, String targetType, JsonNode ids) {
        if (!ids.isArray()) return;
        for (JsonNode id : ids) {
            String val = id.asText("");
            if (!val.isEmpty()) {
                recordImportProvenance(userId, targetType, "nd:" + val, null, false);
            }
        }
    }

    public ArrayNode loadEventsForFold(long userId, LocalDateTime now) {
        String cutoff = now == null ? null : iso(now);
        String sql = cutoff == null
                ? "SELECT * FROM favorite_events WHERE user_id = ? AND kind IN ('like', 'unlike') ORDER BY id ASC"
                : "SELECT * FROM favorite_events WHERE user_id = ? AND kind IN ('like', 'unlike') AND ts <= ? ORDER BY id ASC";
        List<ObjectNode> rows = cutoff == null
                ? jdbc.query(sql, (rs, idx) -> toFoldEventNode(rs), userId)
                : jdbc.query(sql, (rs, idx) -> toFoldEventNode(rs), userId, cutoff);
        ArrayNode arr = mapper.createArrayNode();
        rows.forEach(arr::add);
        return arr;
    }

    public ArrayNode loadSubjectsForFold() {
        ArrayNode arr = mapper.createArrayNode();
        for (SubjectRow row : loadSubjects(null)) {
            ObjectNode node = mapper.createObjectNode();
            node.put("target_type", row.targetType());
            node.put("canonical_key", row.canonicalKey());
            if (row.ref() != null) node.put("ref", row.ref());
            else node.putNull("ref");
            if (row.ndId() != null) node.put("nd_id", row.ndId());
            else node.putNull("nd_id");
            ArrayNode aliases = node.putArray("aliases");
            row.aliases().forEach(aliases::add);
            node.set("data", row.data());
            arr.add(node);
        }
        return arr;
    }

    public List<SubjectRow> loadSubjects(String targetType) {
        String sql = targetType == null
                ? "SELECT id, target_type, canonical_key, ref, nd_id, aliases_json, data_json, enriched_at FROM favorite_subjects ORDER BY id ASC"
                : "SELECT id, target_type, canonical_key, ref, nd_id, aliases_json, data_json, enriched_at FROM favorite_subjects WHERE target_type = ? ORDER BY id ASC";
        return targetType == null
                ? jdbc.query(sql, (rs, idx) -> mapSubject(rs))
                : jdbc.query(sql, (rs, idx) -> mapSubject(rs), targetType);
    }

    public List<SubjectRow> loadPendingAlbumArtistSubjects() {
        return jdbc.query("""
                SELECT id, target_type, canonical_key, ref, nd_id, aliases_json, data_json, enriched_at
                FROM favorite_subjects
                WHERE nd_id IS NULL AND target_type IN ('album', 'artist')
                ORDER BY id ASC
                """, (rs, idx) -> mapSubject(rs));
    }

    @Transactional
    public SubjectRow saveMergedSubject(
            Long existingId,
            List<Long> duplicateIds,
            String targetType,
            String canonicalKey,
            String ref,
            String ndId,
            List<String> aliases,
            ObjectNode data,
            LocalDateTime enrichedAt
    ) {
        for (Long dupId : duplicateIds) {
            jdbc.update("DELETE FROM favorite_subjects WHERE id = ?", dupId);
        }
        String aliasesJson = writeJson(aliases);
        String dataJson = writeJson(data);
        String enriched = iso(enrichedAt);
        if (existingId != null) {
            jdbc.update("""
                    UPDATE favorite_subjects
                    SET ref = ?, nd_id = ?, aliases_json = ?, data_json = ?, enriched_at = ?
                    WHERE id = ?
                    """,
                    ref, ndId, aliasesJson, dataJson, enriched, existingId);
            return new SubjectRow(existingId, targetType, canonicalKey, ref, ndId, aliases, data, enriched);
        }
        jdbc.update("""
                INSERT INTO favorite_subjects (target_type, canonical_key, ref, nd_id, aliases_json, data_json, enriched_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                targetType, canonicalKey, ref, ndId, aliasesJson, dataJson, enriched);
        Long id = jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);
        return new SubjectRow(id == null ? 0L : id, targetType, canonicalKey, ref, ndId, aliases, data, enriched);
    }

    public boolean eventExists(long userId, String eventId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM favorite_events WHERE user_id = ? AND event_id = ?",
                Integer.class, userId, eventId);
        return count != null && count > 0;
    }

    public boolean mirrorPendingEventExists(long userId, String eventId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM favorite_events WHERE user_id = ? AND event_id = ? AND mirror_pending = 1",
                Integer.class, userId, eventId);
        return count != null && count > 0;
    }

    public void insertEventIfAbsent(EventInput ev) {
        jdbc.update("""
                INSERT OR IGNORE INTO favorite_events
                (user_id, event_id, ts, received_at, kind, target_type, ref,
                 nd_song_id, nd_album_id, nd_artist_id, client, context,
                 reverts_event_id, mirror_pending, target_data_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                ev.userId(),
                ev.eventId(),
                iso(ev.ts()),
                iso(ev.receivedAt()),
                ev.kind(),
                ev.targetType(),
                ev.ref(),
                ev.ndSongId(),
                ev.ndAlbumId(),
                ev.ndArtistId(),
                ev.client(),
                ev.context(),
                ev.revertsEventId(),
                ev.mirrorPending() ? 1 : 0,
                ev.targetData() == null ? null : writeJson(ev.targetData())
        );
    }

    public void clearMirrorPending(long userId, String eventId) {
        jdbc.update("UPDATE favorite_events SET mirror_pending = 0 WHERE user_id = ? AND event_id = ?", userId, eventId);
    }

    public void recordSync(long userId, LocalDateTime now) {
        String ts = iso(now);
        jdbc.update("""
                INSERT INTO favorite_sync (user_id, favorites_synced_at, favorites_bootstrapped_at)
                VALUES (?, ?, ?)
                ON CONFLICT(user_id) DO UPDATE SET
                    favorites_synced_at = excluded.favorites_synced_at,
                    favorites_bootstrapped_at = COALESCE(favorite_sync.favorites_bootstrapped_at, excluded.favorites_bootstrapped_at)
                """,
                userId, ts, ts);
    }

    public TrackPair completeTrackIds(String ref, String ndSongId) {
        String resolvedRef = ref;
        String resolvedSong = ndSongId;
        if (resolvedRef != null && !resolvedRef.isBlank() && (resolvedSong == null || resolvedSong.isBlank())) {
            List<String> found = jdbc.queryForList(
                    "SELECT nd_song_id FROM favorite_track_links WHERE ref = ? ORDER BY id DESC LIMIT 1",
                    String.class, resolvedRef);
            if (!found.isEmpty()) resolvedSong = found.getFirst();
        } else if (resolvedSong != null && !resolvedSong.isBlank() && (resolvedRef == null || resolvedRef.isBlank())) {
            List<String> found = jdbc.queryForList(
                    "SELECT ref FROM favorite_track_links WHERE nd_song_id = ? AND ref IS NOT NULL ORDER BY id DESC LIMIT 1",
                    String.class, resolvedSong);
            if (!found.isEmpty()) resolvedRef = found.getFirst();
        }
        return new TrackPair(resolvedRef, resolvedSong);
    }

    public Map<String, TrackPair> primeTrackLinks(List<TrackPair> partial) {
        Map<String, TrackPair> map = new LinkedHashMap<>();
        for (TrackPair pair : partial) {
            TrackPair completed = completeTrackIds(pair.ref(), pair.ndSongId());
            if (completed.ref() != null && completed.ndSongId() != null) {
                map.put(completed.ref() + "\0" + completed.ndSongId(), completed);
            }
        }
        return map;
    }

    public Optional<String> findSongForDeezerAlbum(String deezerAlbumId) {
        List<String> found = jdbc.queryForList(
                "SELECT nd_song_id FROM favorite_track_links WHERE deezer_album_id = ? ORDER BY id DESC LIMIT 1",
                String.class, deezerAlbumId);
        return found.isEmpty() ? Optional.empty() : Optional.ofNullable(found.getFirst());
    }

    public Set<TypeKey> importedTargets(long userId) {
        List<TypeKey> rows = jdbc.query(
                "SELECT target_type, target_key FROM favorite_import_provenance WHERE user_id = ?",
                (rs, idx) -> new TypeKey(rs.getString("target_type"), rs.getString("target_key")),
                userId);
        return new LinkedHashSet<>(rows);
    }

    public List<String> pendingLikeRefs(long userId) {
        List<String> rows = jdbc.queryForList("""
                SELECT DISTINCT ref FROM favorite_import_provenance
                WHERE user_id = ? AND target_type = 'track' AND pending_like = 1 AND ref IS NOT NULL
                ORDER BY id ASC
                """, String.class, userId);
        return rows;
    }

    public void clearPendingLikeRefs(long userId, List<String> refs) {
        for (String ref : refs) {
            if (ref == null || ref.isBlank()) continue;
            jdbc.update("""
                    UPDATE favorite_import_provenance
                    SET pending_like = 0
                    WHERE user_id = ? AND target_type = 'track' AND ref = ?
                    """, userId, ref);
        }
    }

    public static String iso(LocalDateTime value) {
        return value.format(value.getNano() == 0 ? DateTimeFormatter.ISO_LOCAL_DATE_TIME : ISO_MICRO);
    }

    public static LocalDateTime parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String text = raw.strip().replace(' ', 'T');
        try {
            return OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException ignoredAgain) {
                return null;
            }
        }
    }

    private ObjectNode toFoldEventNode(ResultSet rs) throws SQLException {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", rs.getLong("id"));
        node.put("user_id", rs.getLong("user_id"));
        node.put("event_id", rs.getString("event_id"));
        node.put("ts", rs.getString("ts"));
        node.put("received_at", rs.getString("received_at"));
        node.put("kind", rs.getString("kind"));
        node.put("target_type", rs.getString("target_type"));
        putNullable(node, "ref", rs.getString("ref"));
        putNullable(node, "nd_song_id", rs.getString("nd_song_id"));
        putNullable(node, "nd_album_id", rs.getString("nd_album_id"));
        putNullable(node, "nd_artist_id", rs.getString("nd_artist_id"));
        putNullable(node, "client", rs.getString("client"));
        putNullable(node, "context", rs.getString("context"));
        putNullable(node, "reverts_event_id", rs.getString("reverts_event_id"));
        node.put("mirror_pending", rs.getInt("mirror_pending") != 0);
        String td = rs.getString("target_data_json");
        node.set("target_data", td == null || td.isBlank() ? mapper.nullNode() : parseJson(td));
        return node;
    }

    private SubjectRow mapSubject(ResultSet rs) throws SQLException {
        List<String> aliases = new ArrayList<>();
        JsonNode aliasesNode = parseJson(rs.getString("aliases_json"));
        if (aliasesNode.isArray()) aliasesNode.forEach(a -> aliases.add(a.asText()));
        JsonNode dataNode = parseJson(rs.getString("data_json"));
        ObjectNode data = dataNode.isObject() ? (ObjectNode) dataNode : mapper.createObjectNode();
        return new SubjectRow(
                rs.getLong("id"),
                rs.getString("target_type"),
                rs.getString("canonical_key"),
                rs.getString("ref"),
                rs.getString("nd_id"),
                aliases,
                data,
                rs.getString("enriched_at")
        );
    }

    private void ensureLibraryTrackColumns() {
        Set<String> cols = new java.util.HashSet<>();
        jdbc.query("PRAGMA table_info(favorite_library_tracks)", rs -> {
            cols.add(rs.getString("name"));
        });
        if (!cols.contains("deezer_track_id")) {
            jdbc.execute("ALTER TABLE favorite_library_tracks ADD COLUMN deezer_track_id TEXT");
        }
        if (!cols.contains("explicit")) {
            jdbc.execute("ALTER TABLE favorite_library_tracks ADD COLUMN explicit INTEGER");
        }
    }

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return true;
            }
            return false;
        }
    }

    private static boolean tableExists(Connection conn, String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String normalizeTimestampOrNow(String raw) {
        LocalDateTime parsed = parseTimestamp(raw);
        return iso(parsed != null ? parsed : LocalDateTime.now(ZoneOffset.UTC));
    }

    private static String normalizeNullableTimestamp(String raw) {
        LocalDateTime parsed = parseTimestamp(raw);
        return parsed == null ? null : iso(parsed);
    }

    private static String nonBlankJson(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw;
    }

    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) return mapper.createObjectNode();
        try {
            return mapper.readTree(raw);
        } catch (JsonProcessingException ex) {
            return mapper.createObjectNode();
        }
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private static void putNullable(ObjectNode node, String field, String val) {
        if (val == null || val.isEmpty()) node.putNull(field);
        else node.put(field, val);
    }
}
