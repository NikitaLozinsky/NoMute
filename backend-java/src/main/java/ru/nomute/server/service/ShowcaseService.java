package ru.nomute.server.service;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.model.ServerModels.CreateShowcaseRequest;
import ru.nomute.server.model.ServerModels.ShowcaseItem;
import ru.nomute.server.model.ServerModels.ShowcaseResponse;

import java.time.Instant;
import java.util.List;

/**
 * Manages the SQLite-backed Server Showcase so guests and friends always see useful,
 * interactive collections and entry points even on a freshly initialized server.
 */
@Service
public class ShowcaseService {

    private final JdbcTemplate jdbc;
    private final NoMuteProperties props;

    public ShowcaseService(JdbcTemplate jdbc, NoMuteProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @PostConstruct
    void initSchemaAndSeed() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS showcase_items (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    subtitle TEXT NOT NULL,
                    badge TEXT NOT NULL,
                    icon TEXT NOT NULL,
                    target_path TEXT NOT NULL,
                    pinned INTEGER NOT NULL DEFAULT 1,
                    created_at TEXT NOT NULL
                )
                """);

        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM showcase_items", Integer.class);
        if (count != null && count == 0) {
            seedDefaults();
        }
    }

    private void seedDefaults() {
        String now = Instant.now().toString();
        insertRow("ИИ-ассистент подбора", "Опишите настроение, отправьте скриншот или список — подберём и скачаем треки", "AI", "sparkle", "/assistant", true, now);
        insertRow("Поиск и скачивание", "Находите артистов, альбомы и синглы — сразу в общую медиатеку", "Каталог", "search", "/search", true, now);
        insertRow("Импорт из Яндекс и Spotify", "Перенесите ♥ лайки, плейлисты и любимые альбомы за пару кликов", "Миграция", "transfer", "/import", true, now);
        insertRow("Загрузить свою музыку", "Добавьте FLAC/MP3 файлы с ПК или телефона — сразу появятся у всех в плеере", "Файлы", "upload", "/upload", false, now);
    }

    private void insertRow(String title, String subtitle, String badge, String icon, String targetPath, boolean pinned, String createdAt) {
        jdbc.update(
                "INSERT INTO showcase_items (title, subtitle, badge, icon, target_path, pinned, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                title, subtitle, badge, icon, targetPath, pinned ? 1 : 0, createdAt
        );
    }

    public ShowcaseResponse getShowcase() {
        List<ShowcaseItem> items = jdbc.query(
                "SELECT id, title, subtitle, badge, icon, target_path, pinned, created_at FROM showcase_items ORDER BY pinned DESC, id ASC",
                (rs, rowNum) -> new ShowcaseItem(
                        rs.getLong("id"),
                        rs.getString("title"),
                        rs.getString("subtitle"),
                        rs.getString("badge"),
                        rs.getString("icon"),
                        rs.getString("target_path"),
                        rs.getInt("pinned") != 0,
                        rs.getString("created_at")
                )
        );
        return new ShowcaseResponse(
                props.nodeName(),
                "Сервер NoMute на связи",
                "Музыкальная библиотека, подборки и загрузка новых треков работают через ваш Java-сервер.",
                items,
                List.of("Lo-Fi Beats", "Synthwave", "Indie Rock", "Night Drive", "Ambient")
        );
    }

    public ShowcaseItem createItem(CreateShowcaseRequest req) {
        String now = Instant.now().toString();
        String badge = req.badge() != null && !req.badge().isBlank() ? req.badge().trim() : "Подборка";
        String icon = req.icon() != null && !req.icon().isBlank() ? req.icon().trim() : "sparkle";
        insertRow(req.title().trim(), req.subtitle().trim(), badge, icon, req.target_path().trim(), true, now);
        Long id = jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);
        return new ShowcaseItem(id != null ? id : 0L, req.title().trim(), req.subtitle().trim(), badge, icon, req.target_path().trim(), true, now);
    }

    public boolean deleteItem(long id) {
        return jdbc.update("DELETE FROM showcase_items WHERE id = ?", id) > 0;
    }
}
