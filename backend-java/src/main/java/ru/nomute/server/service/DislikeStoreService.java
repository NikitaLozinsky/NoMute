package ru.nomute.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.nomute.server.config.NoMuteProperties;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SQLite-backed persistence for user track and artist dislikes («Не нравится»)
 * with idempotent read-only migration from Python Hub and best-effort audit delivery.
 */
@Service
public class DislikeStoreService {

    private static final Logger LOG = LoggerFactory.getLogger(DislikeStoreService.class);
    private static final DateTimeFormatter SQLITE_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");

    public record DislikeOut(
            long id,
            String ref,
            String nd_song_id,
            String artist_ref,
            String artist,
            String title,
            String source,
            String created_at
    ) {}

    private static final RowMapper<DislikeOut> ROW_MAPPER = (rs, idx) -> new DislikeOut(
            rs.getLong("id"),
            rs.getString("ref"),
            rs.getString("nd_song_id"),
            rs.getString("artist_ref"),
            rs.getString("artist"),
            rs.getString("title"),
            rs.getString("source"),
            isoOut(rs.getString("created_at"))
    );

    private final JdbcTemplate jdbc;
    private final FavoriteStoreService favoriteStore;
    private final NoMuteProperties props;
    private final ObjectMapper mapper;
    private final HttpClient hubHttp = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public DislikeStoreService(
            JdbcTemplate jdbc,
            FavoriteStoreService favoriteStore,
            NoMuteProperties props,
            ObjectMapper mapper
    ) {
        this.jdbc = jdbc;
        this.favoriteStore = favoriteStore;
        this.props = props;
        this.mapper = mapper;
    }

    @PostConstruct
    public void init() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS dislikes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    ref TEXT,
                    nd_song_id TEXT,
                    artist_ref TEXT,
                    artist TEXT,
                    title TEXT,
                    source TEXT NOT NULL,
                    created_at TEXT NOT NULL
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_dislikes_user_created ON dislikes(user_id, created_at DESC, id DESC)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_dislikes_user_ref ON dislikes(user_id, ref)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_dislikes_user_nd ON dislikes(user_id, nd_song_id)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_dislikes_user_artist_ref ON dislikes(user_id, artist_ref)");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS dislike_migrations (
                    id TEXT PRIMARY KEY,
                    completed_at TEXT NOT NULL
                )
                """);

        if (props.localDislikesEnabled() && !props.hubDbPath().isBlank()) {
            Boolean done = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM dislike_migrations WHERE id='hub-dislikes-v1')",
                    Boolean.class);
            if (!Boolean.TRUE.equals(done)) {
                Path p = Path.of(props.hubDbPath());
                if (!Files.isRegularFile(p)) {
                    throw new IllegalStateException("Hub dislikes import source does not exist: " + p);
                }
                migrateFromHubDb(p);
                jdbc.update("INSERT OR IGNORE INTO dislike_migrations VALUES ('hub-dislikes-v1', ?)", nowSqlite());
            }
        }
    }

    @Transactional
    public int migrateFromHubDb(Path sourcePath) {
        if (sourcePath == null || !Files.isRegularFile(sourcePath)) return 0;
        String url = "jdbc:sqlite:file:" + sourcePath.toAbsolutePath().normalize() + "?mode=ro";
        int copied = 0;
        try (Connection conn = DriverManager.getConnection(url)) {
            if (!tableExists(conn, "dislikes")) return 0;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("""
                         SELECT id, user_id, ref, nd_song_id, artist_ref, artist, title, source, created_at
                         FROM dislikes ORDER BY id ASC
                         """)) {
                while (rs.next()) {
                    copied += jdbc.update("""
                            INSERT OR IGNORE INTO dislikes
                            (id, user_id, ref, nd_song_id, artist_ref, artist, title, source, created_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """,
                            rs.getLong("id"),
                            rs.getLong("user_id"),
                            cleanNullable(rs.getString("ref")),
                            cleanNullable(rs.getString("nd_song_id")),
                            cleanNullable(rs.getString("artist_ref")),
                            rs.getString("artist"),
                            rs.getString("title"),
                            nonBlankOr(rs.getString("source"), "pwa"),
                            normalizeTimestampOrNow(rs.getString("created_at"))
                    );
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to migrate dislikes from Hub DB: " + sourcePath, ex);
        }
        return copied;
    }

    public List<DislikeOut> listDislikes(long userId, String beforeIso) {
        if (beforeIso != null && !beforeIso.isBlank()) {
            String cutoff = normalizeTimestamp(beforeIso);
            if (cutoff != null) {
                return jdbc.query("""
                        SELECT * FROM dislikes
                        WHERE user_id = ? AND created_at <= ?
                        ORDER BY created_at DESC, id DESC
                        """, ROW_MAPPER, userId, cutoff);
            }
        }
        return jdbc.query("""
                SELECT * FROM dislikes
                WHERE user_id = ?
                ORDER BY created_at DESC, id DESC
                """, ROW_MAPPER, userId);
    }

    @Transactional
    public DislikeOut addDislike(
            long userId,
            String ref,
            String ndSongId,
            String artistRef,
            String artist,
            String title,
            String source,
            boolean complete
    ) {
        String cleanArtistRef = cleanNullable(artistRef);
        String cleanRef = cleanNullable(ref);
        String cleanNd = cleanNullable(ndSongId);
        if (cleanArtistRef == null && complete) {
            var completed = favoriteStore.completeTrackIds(cleanRef, cleanNd);
            cleanRef = cleanNullable(completed.ref());
            cleanNd = cleanNullable(completed.ndSongId());
        }
        List<Object> params = new ArrayList<>();
        String where = targetWhereClause(userId, cleanRef, cleanNd, cleanArtistRef, params);
        if (where == null) return null;

        List<DislikeOut> existing = jdbc.query(
                "SELECT * FROM dislikes WHERE " + where + " ORDER BY id ASC LIMIT 1",
                ROW_MAPPER,
                params.toArray()
        );
        if (!existing.isEmpty()) {
            DislikeOut cur = existing.getFirst();
            String nextRef = cleanArtistRef != null ? cur.ref() : firstNonNull(cur.ref(), cleanRef);
            String nextNd = cleanArtistRef != null ? cur.nd_song_id() : firstNonNull(cur.nd_song_id(), cleanNd);
            String nextArtist = firstNonNull(cur.artist(), artist);
            String nextTitle = firstNonNull(cur.title(), title);
            jdbc.update("""
                    UPDATE dislikes
                    SET ref = ?, nd_song_id = ?, artist = ?, title = ?
                    WHERE id = ?
                    """, nextRef, nextNd, nextArtist, nextTitle, cur.id());
            return jdbc.queryForObject("SELECT * FROM dislikes WHERE id = ?", ROW_MAPPER, cur.id());
        }

        String now = nowSqlite();
        String safeSource = nonBlankOr(source, "pwa");
        if (safeSource.length() > 16) safeSource = safeSource.substring(0, 16);
        List<DislikeOut> inserted = jdbc.query("""
                INSERT INTO dislikes (user_id, ref, nd_song_id, artist_ref, artist, title, source, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING *
                """,
                ROW_MAPPER,
                userId,
                cleanArtistRef != null ? null : cleanRef,
                cleanArtistRef != null ? null : cleanNd,
                cleanArtistRef,
                artist,
                title,
                safeSource,
                now
        );
        return inserted.getFirst();
    }

    @Transactional
    public int removeDislikes(long userId, String ref, String ndSongId, String artistRef, boolean complete) {
        String cleanArtistRef = cleanNullable(artistRef);
        String cleanRef = cleanNullable(ref);
        String cleanNd = cleanNullable(ndSongId);
        if (cleanArtistRef == null && complete) {
            var completed = favoriteStore.completeTrackIds(cleanRef, cleanNd);
            cleanRef = cleanNullable(completed.ref());
            cleanNd = cleanNullable(completed.ndSongId());
        }
        List<Object> params = new ArrayList<>();
        String where = targetWhereClause(userId, cleanRef, cleanNd, cleanArtistRef, params);
        if (where == null) return 0;
        return jdbc.update("DELETE FROM dislikes WHERE " + where, params.toArray());
    }

    @Transactional
    public DislikeOut removeDislikeById(long userId, long dislikeId) {
        List<DislikeOut> rows = jdbc.query(
                "SELECT * FROM dislikes WHERE id = ? AND user_id = ?",
                ROW_MAPPER, dislikeId, userId);
        if (rows.isEmpty()) return null;
        jdbc.update("DELETE FROM dislikes WHERE id = ? AND user_id = ?", dislikeId, userId);
        return rows.getFirst();
    }

    public static String dislikeSource(String client) {
        if (client == null || client.isBlank()) return "pwa";
        return client.startsWith("app") ? "app" : client.substring(0, Math.min(16, client.length()));
    }

    /**
     * Best-effort audit forwarding so Hub `play_events` records dislike/undislike history
     * while recommendations/insights remain hosted in Python.
     */
    public void notifyHubDislikeEvent(
            long userId,
            String sessionToken,
            String kind,
            String ref,
            String ndSongId,
            String client,
            String context,
            String targetType
    ) {
        String baseUrl = props.pythonHubUrl();
        if (baseUrl == null || baseUrl.isBlank()) return;
        if ((props.internalSecret() == null || props.internalSecret().isBlank())
                && (props.hubSecretKey() == null || props.hubSecretKey().isBlank())) {
            return;
        }
        String key = HubSessionService.resolveInternalKey(props);

        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("user_id", userId);
            body.put("kind", kind);
            body.put("ref", ref);
            body.put("nd_song_id", ndSongId);
            body.put("client", client == null || client.isBlank() ? "pwa" : client);
            body.put("context", context);
            body.put("target_type", targetType == null ? "track" : targetType);
            byte[] payload = mapper.writeValueAsBytes(body);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl.replaceAll("/+$", "") + "/internal/plays/dislike-event"))
                    .timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json")
                    .header(HubSessionService.INTERNAL_KEY_HEADER, key);
            if (sessionToken != null && !sessionToken.isBlank()) {
                builder.header("Cookie", HubSessionService.SESSION_COOKIE + "=" + sessionToken);
            }
            HttpRequest req = builder.POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
            HttpResponse<Void> resp = hubHttp.send(req, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() >= 400) {
                LOG.warn("Hub dislike audit hook returned HTTP {}", resp.statusCode());
            }
        } catch (Exception ex) {
            LOG.debug("Hub dislike audit hook skipped ({}): {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private static String targetWhereClause(
            long userId,
            String ref,
            String ndSongId,
            String artistRef,
            List<Object> params
    ) {
        if (artistRef != null) {
            params.add(userId);
            params.add(artistRef);
            return "user_id = ? AND artist_ref = ?";
        }
        List<String> parts = new ArrayList<>();
        if (ref != null) {
            parts.add("ref = ?");
            params.add(ref);
        }
        if (ndSongId != null) {
            parts.add("nd_song_id = ?");
            params.add(ndSongId);
        }
        if (parts.isEmpty()) return null;
        params.add(0, userId);
        return "user_id = ? AND (" + String.join(" OR ", parts) + ")";
    }

    private static String cleanNullable(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static String nonBlankOr(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    private static String firstNonNull(String first, String second) {
        return first != null ? first : second;
    }

    private static String nowSqlite() {
        return SQLITE_DT.format(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
    }

    private static String isoOut(String sqliteDt) {
        return sqliteDt == null ? null : sqliteDt.replace(' ', 'T');
    }

    private static String normalizeTimestampOrNow(String raw) {
        String parsed = normalizeTimestamp(raw);
        return parsed != null ? parsed : nowSqlite();
    }

    static String normalizeTimestamp(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String text = raw.strip();
        try {
            if (text.endsWith("Z") || text.matches(".*[+-]\\d{2}:\\d{2}$")) {
                return SQLITE_DT.format(OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
            }
            return SQLITE_DT.format(LocalDateTime.parse(text.replace(' ', 'T')));
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
