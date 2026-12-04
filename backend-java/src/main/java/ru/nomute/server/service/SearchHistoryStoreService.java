package ru.nomute.server.service;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.nomute.server.config.NoMuteProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * SQLite-backed persistence for per-user recent search queries (30-item LRU)
 * with idempotent read-only import from a Python Hub SQLite database.
 */
@Service
public class SearchHistoryStoreService {

    public static final int HISTORY_LIMIT = 30;
    private static final DateTimeFormatter SQLITE_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");

    private final JdbcTemplate jdbc;
    private final NoMuteProperties props;

    public SearchHistoryStoreService(JdbcTemplate jdbc, NoMuteProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @PostConstruct
    public void init() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS search_history (
                    user_id INTEGER NOT NULL,
                    query_key TEXT NOT NULL,
                    query TEXT NOT NULL,
                    searched_at TEXT NOT NULL,
                    PRIMARY KEY (user_id, query_key)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_search_history_user_time ON search_history(user_id, searched_at DESC, query_key ASC)");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS search_history_migrations (
                    id TEXT PRIMARY KEY,
                    completed_at TEXT NOT NULL
                )
                """);

        if (props.localSearchHistoryEnabled() && !props.hubDbPath().isBlank()) {
            Boolean done = jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM search_history_migrations WHERE id='hub-search-history-v1')",
                    Boolean.class);
            if (!Boolean.TRUE.equals(done)) {
                Path p = Path.of(props.hubDbPath());
                if (!Files.isRegularFile(p)) {
                    throw new IllegalStateException("Hub search_history import source does not exist: " + p);
                }
                migrateFromHubDb(p);
                jdbc.update("INSERT OR IGNORE INTO search_history_migrations VALUES ('hub-search-history-v1', ?)", now());
            }
        }
    }

    @Transactional
    public int migrateFromHubDb(Path sourcePath) {
        if (sourcePath == null || !Files.isRegularFile(sourcePath)) return 0;
        String url = "jdbc:sqlite:file:" + sourcePath.toAbsolutePath().normalize() + "?mode=ro";
        int copied = 0;
        try (Connection conn = DriverManager.getConnection(url)) {
            if (!tableExists(conn, "search_history")) return 0;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT user_id, query_key, query, searched_at FROM search_history")) {
                while (rs.next()) {
                    copied += jdbc.update(
                            "INSERT OR IGNORE INTO search_history (user_id, query_key, query, searched_at) VALUES (?, ?, ?, ?)",
                            rs.getLong("user_id"),
                            rs.getString("query_key"),
                            rs.getString("query"),
                            rs.getString("searched_at")
                    );
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to migrate search_history from Hub DB: " + sourcePath, ex);
        }
        return copied;
    }

    public List<String> recentQueries(long userId) {
        return jdbc.queryForList(
                "SELECT query FROM search_history WHERE user_id = ? ORDER BY searched_at DESC, query_key ASC LIMIT " + HISTORY_LIMIT,
                String.class,
                userId
        );
    }

    @Transactional
    public void remember(long userId, String query) {
        remember(userId, query, now());
    }

    @Transactional
    public void remember(long userId, String query, String searchedAt) {
        String key = query.toLowerCase(Locale.ROOT);
        jdbc.update("""
                INSERT INTO search_history (user_id, query_key, query, searched_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(user_id, query_key) DO UPDATE SET
                    query = excluded.query,
                    searched_at = excluded.searched_at
                """,
                userId, key, query, searchedAt);
        jdbc.update("""
                DELETE FROM search_history
                WHERE user_id = ?
                  AND query_key NOT IN (
                      SELECT query_key FROM search_history
                      WHERE user_id = ?
                      ORDER BY searched_at DESC, query_key ASC
                      LIMIT ?
                  )
                """,
                userId, userId, HISTORY_LIMIT);
    }

    public void clear(long userId) {
        jdbc.update("DELETE FROM search_history WHERE user_id = ?", userId);
    }

    private static String now() {
        return SQLITE_DT.format(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
    }

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
