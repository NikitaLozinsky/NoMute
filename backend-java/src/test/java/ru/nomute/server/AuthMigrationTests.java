package ru.nomute.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.sqlite.SQLiteDataSource;
import jakarta.servlet.http.Cookie;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.security.HubSecrets;
import ru.nomute.server.service.AccountStoreService;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AuthMigrationTests {
    @TempDir Path temp;

    static String key() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        return Base64.getUrlEncoder().encodeToString(bytes);
    }

    static NoMuteProperties properties(Map<String, Object> overrides) {
        var values = new HashMap<String, Object>();
        values.put("nomute.hub-secret-key", key());
        values.put("nomute.local-auth-enabled", true);
        overrides.forEach((k, v) -> values.put("nomute." + k, v));
        return new Binder(new MapConfigurationPropertySource(values)).bind("nomute", Bindable.of(NoMuteProperties.class)).get();
    }

    static JdbcTemplate database(Path path) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + path);
        return new JdbcTemplate(source);
    }

    // Hub models.py DDL: nullable timestamps, integer PKs and TEXT Fernet/hash fields are intentional.
    private JdbcTemplate hub(Path path, String encrypted) {
        var db = database(path);
        db.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, nd_username VARCHAR(128) NOT NULL UNIQUE, nd_password_enc TEXT NOT NULL, is_admin BOOLEAN NOT NULL, created_at DATETIME NOT NULL, google_sub VARCHAR(255) UNIQUE, google_email VARCHAR(320), email VARCHAR(320) UNIQUE, last_seen_at DATETIME)");
        db.execute("CREATE UNIQUE INDEX uq_users_nd_username_nocase ON users(nd_username COLLATE NOCASE)");
        db.execute("CREATE TABLE sessions (id VARCHAR(64) PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL)");
        db.execute("CREATE TABLE invites (id INTEGER PRIMARY KEY, code VARCHAR(32) NOT NULL UNIQUE, note VARCHAR(128) NOT NULL, created_by INTEGER REFERENCES users(id), created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, used_at DATETIME, used_by INTEGER REFERENCES users(id))");
        db.execute("CREATE TABLE email_codes (id INTEGER PRIMARY KEY, email VARCHAR(320) NOT NULL, code_hash VARCHAR(64) NOT NULL, created_at DATETIME NOT NULL, expires_at DATETIME NOT NULL, attempts INTEGER NOT NULL, used_at DATETIME)");
        db.update("INSERT INTO users VALUES(42,'Alice',?,1,'2026-01-01 01:02:03.000004','google-sub','alice@example.com','alice@example.com','2026-02-01 02:03:04.000005')", encrypted);
        db.update("INSERT INTO sessions VALUES(?,42,'2026-01-02 00:00:00.123456','2099-01-01 00:00:00.000000')", HubSecrets.hashToken("old-cookie"));
        db.update("INSERT INTO invites VALUES(51,'ABCDEFGH','Note',42,'2026-01-01 00:00:00.000000','2099-01-01 00:00:00.000000',NULL,NULL)");
        db.update("INSERT INTO email_codes VALUES(61,'new@example.com','hash','2026-01-01 00:00:00.000000','2099-01-01 00:00:00.000000',2,NULL)");
        return db;
    }

    @Test
    void importsAllHubColumnsWithoutChangingSourceAndOldCookieDecrypts() throws Exception {
        Path source = temp.resolve("hub.sqlite3");
        String encrypted = HubSecretsTests.fixture("secrets").path(0).path("encrypted").asText();
        var old = hub(source, encrypted);
        byte[] before = Files.readAllBytes(source);
        var db = database(temp.resolve("nomute.db"));
        var props = properties(Map.of("hub-db-path", source.toString()));
        var store = new AccountStoreService(db, props);
        for (String table : new String[]{"users", "sessions", "invites", "email_codes"}) {
            assertEquals(old.queryForList("SELECT * FROM " + table), db.queryForList("SELECT * FROM " + table));
        }
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("hm_session", "old-cookie"));
        var sessionService = new HubSessionService(props, new ObjectMapper(), store);
        var user = sessionService.requireUser(request);
        assertEquals(42, user.id());
        assertEquals("Alice", user.username());
        assertTrue(user.isAdmin());
        assertEquals(HubSecretsTests.fixture("secrets").path(0).path("plain").asText(), user.password());
        assertEquals(encrypted, store.user(42).passwordEnc());
        assertArrayEquals(before, Files.readAllBytes(source));
        store.logout("old-cookie");
        new AccountStoreService(db, props);
        assertThrows(HubApiException.class, () -> sessionService.requireUser(request));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM sessions", Integer.class));
        assertArrayEquals(before, Files.readAllBytes(source));
    }

    @Test
    void refusesNonEmptyDestinationAndRollsBackInvalidSource() throws Exception {
        Path source = temp.resolve("hub.sqlite3");
        var old = hub(source, new HubSecrets(key()).encrypt("password"));
        var db = database(temp.resolve("nomute.db"));
        var props = properties(Map.of());
        var store = new AccountStoreService(db, props);
        db.update("INSERT INTO users(id,nd_username,nd_password_enc,created_at) VALUES(1,'Existing','cipher',?)", AccountStoreService.now());
        assertThrows(IllegalStateException.class, () -> store.importHub(source));
        assertEquals("Existing", store.user(1).username());
        db.update("DELETE FROM users");
        assertThrows(IllegalStateException.class, () -> store.importHub(temp.resolve("nomute.db")));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM auth_migrations", Integer.class));
        old.update("INSERT INTO sessions VALUES('orphan',999,'2026-01-01','2099-01-01')");
        assertThrows(IllegalStateException.class, () -> store.importHub(source));
        for (String table : new String[]{"users", "sessions", "invites", "email_codes", "auth_migrations"}) {
            assertEquals(0, db.queryForObject("SELECT count(*) FROM " + table, Integer.class));
        }
        old.update("DELETE FROM sessions WHERE id='orphan'");
        old.update("UPDATE users SET nd_password_enc='invalid'");
        assertThrows(IllegalStateException.class, () -> store.importHub(source));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM users", Integer.class));
        Path missing = temp.resolve("missing.sqlite3");
        assertThrows(IllegalStateException.class, () -> store.importHub(missing));
        assertFalse(Files.exists(missing));
    }

    @Test
    void legacyModeDoesNotImportOrRequireFernetKeyAndDefaultsRemainStable() {
        var props = properties(Map.of("local-auth-enabled", false, "hub-secret-key", "", "hub-db-path", temp.resolve("absent").toString()));
        new AccountStoreService(database(temp.resolve("nomute.db")), props);
        assertEquals(587, props.smtpPort());
        assertEquals(450, props.emailDailyLimit());
        assertEquals(15, props.emailCodeMinutes());
        assertEquals(60, props.sessionDays());
        assertEquals(7, props.inviteDays());
        assertEquals("http://127.0.0.1:4533", props.navidromeUrl());
    }
}
