package ru.nomute.server.service;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.security.HubSecrets;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Supplier;

/** Owns the Hub-compatible auth schema. The import is a single, fail-closed cutover, never a sync. */
@Service
public class AccountStoreService {
    public record User(long id, String username, String passwordEnc, boolean isAdmin,
                       String googleSub, String googleEmail, String email) {}
    public record Invite(long id, String note, String expiresAt, String usedAt) {}
    public record InviteOut(long id, String code, String note, String status, String created_at,
                            String expires_at, String used_at, String used_by) {}
    public record AdminUserOut(long id, String username, boolean is_admin, String created_at,
                               String last_seen_at, String google_email, String email, String invite_note) {}
    private static final String INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    public record EmailCode(long id, String hash, String expiresAt, int attempts) {}
    private static final RowMapper<User> USER = (r, n) -> new User(r.getLong("id"), r.getString("nd_username"),
            r.getString("nd_password_enc"), r.getBoolean("is_admin"), r.getString("google_sub"),
            r.getString("google_email"), r.getString("email"));
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");
    final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final NoMuteProperties props;

    public AccountStoreService(JdbcTemplate db, NoMuteProperties props) {
        this.db = db;
        this.props = props;
        transactions = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        db.execute("CREATE TABLE IF NOT EXISTS users (id INTEGER PRIMARY KEY AUTOINCREMENT, nd_username TEXT NOT NULL, nd_password_enc TEXT NOT NULL, is_admin BOOLEAN NOT NULL DEFAULT 0, created_at TEXT NOT NULL, google_sub TEXT, google_email TEXT, email TEXT, last_seen_at TEXT)");
        db.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_users_nd_username_nocase ON users(nd_username COLLATE NOCASE)");
        db.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_users_email ON users(email)");
        db.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_users_google_sub ON users(google_sub)");
        db.execute("CREATE TABLE IF NOT EXISTS sessions (id TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id), created_at TEXT NOT NULL, expires_at TEXT NOT NULL)");
        db.execute("CREATE INDEX IF NOT EXISTS ix_sessions_user_id ON sessions(user_id)");
        db.execute("CREATE TABLE IF NOT EXISTS invites (id INTEGER PRIMARY KEY AUTOINCREMENT, code TEXT NOT NULL UNIQUE, note TEXT NOT NULL DEFAULT '', created_by INTEGER REFERENCES users(id), created_at TEXT NOT NULL, expires_at TEXT NOT NULL, used_at TEXT, used_by INTEGER REFERENCES users(id))");
        db.execute("CREATE TABLE IF NOT EXISTS email_codes (id INTEGER PRIMARY KEY AUTOINCREMENT, email TEXT NOT NULL, code_hash TEXT NOT NULL, created_at TEXT NOT NULL, expires_at TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, used_at TEXT)");
        db.execute("CREATE INDEX IF NOT EXISTS ix_email_codes_email ON email_codes(email)");
        db.execute("CREATE INDEX IF NOT EXISTS ix_email_codes_created_at ON email_codes(created_at)");
        db.execute("CREATE TABLE IF NOT EXISTS auth_migrations (id TEXT PRIMARY KEY, completed_at TEXT NOT NULL)");
        if (props.localAuthEnabled()) {
            new HubSecrets(props.hubSecretKey()); // Fail at startup, before accepting accounts with an unusable key.
            if (!props.hubDbPath().isBlank()) importHub(Path.of(props.hubDbPath()));
        }
    }

    public <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    public void importHub(Path source) {
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM auth_migrations WHERE id='hub-auth-v1')", Boolean.class))) return;
        if (!Files.isRegularFile(source)) throw new IllegalStateException("Hub auth import source does not exist");
        try {
            String target = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
            if (target != null && !target.isBlank() && Files.isSameFile(source, Path.of(target))) {
                throw new IllegalStateException("Hub auth import source must differ from the destination");
            }
        } catch (java.io.IOException ex) { throw new IllegalStateException("Cannot resolve Hub auth import source"); }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + source.toAbsolutePath().toUri() + "?mode=ro")) {
            connection.setAutoCommit(false); // One consistent read snapshot, including a live WAL if present.
            transaction(() -> {
                if (db.queryForObject("SELECT count(*) FROM auth_migrations WHERE id='hub-auth-v1'", Integer.class) != 0) return null;
                for (String table : List.of("users", "sessions", "invites", "email_codes")) {
                    if (db.queryForObject("SELECT count(*) FROM " + table, Integer.class) != 0) {
                        throw new IllegalStateException("Hub auth import requires an empty auth database");
                    }
                }
                var secrets = new HubSecrets(props.hubSecretKey());
                for (String table : List.of("users", "sessions", "invites", "email_codes")) {
                    String columns = switch (table) {
                        case "users" -> "id,nd_username,nd_password_enc,is_admin,created_at,google_sub,google_email,email,last_seen_at";
                        case "sessions" -> "id,user_id,created_at,expires_at";
                        case "invites" -> "id,code,note,created_by,created_at,expires_at,used_at,used_by";
                        default -> "id,email,code_hash,created_at,expires_at,attempts,used_at";
                    };
                    try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT " + columns + " FROM " + table)) {
                        int count = columns.split(",").length;
                        String placeholders = String.join(",", java.util.Collections.nCopies(count, "?"));
                        while (rows.next()) {
                            if (table.equals("users")) secrets.decrypt(rows.getString("nd_password_enc"));
                            Object[] values = new Object[count];
                            for (int i = 0; i < count; i++) values[i] = rows.getObject(i + 1);
                            db.update("INSERT INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")", values);
                        }
                    } catch (java.sql.SQLException ex) {
                        throw new IllegalStateException("Hub auth import failed; source was not modified");
                    }
                }
                if (db.queryForObject("SELECT count(*) FROM sessions s LEFT JOIN users u ON u.id=s.user_id WHERE u.id IS NULL", Integer.class) != 0) {
                    throw new IllegalStateException("Hub auth import contains orphaned sessions");
                }
                db.update("INSERT INTO auth_migrations VALUES ('hub-auth-v1', ?)", now());
                return null;
            });
        } catch (java.sql.SQLException ex) {
            throw new IllegalStateException("Cannot read Hub auth import source");
        }
    }

    public User user(long id) { return first(db.query("SELECT * FROM users WHERE id=?", USER, id)); }
    public User byName(String name) { return first(db.query("SELECT * FROM users WHERE nd_username=? COLLATE NOCASE", USER, name)); }
    public User byEmail(String email) { return first(db.query("SELECT * FROM users WHERE email=?", USER, email)); }
    public User byGoogle(String sub) { return first(db.query("SELECT * FROM users WHERE google_sub=?", USER, sub)); }

    User saveLogin(String username, String passwordEnc, boolean admin) {
        db.update("""
                INSERT INTO users(nd_username,nd_password_enc,is_admin,created_at,last_seen_at) VALUES(?,?,?,?,?)
                ON CONFLICT(nd_username COLLATE NOCASE) DO UPDATE SET nd_username=excluded.nd_username,
                nd_password_enc=excluded.nd_password_enc,is_admin=excluded.is_admin,last_seen_at=excluded.last_seen_at
                """, username, passwordEnc, admin, now(), now());
        return byName(username);
    }

    String session(User user) {
        String token = HubSecrets.newSessionToken();
        db.update("INSERT INTO sessions VALUES(?,?,?,?)", HubSecrets.hashToken(token), user.id(), now(), date(Instant.now().plusSeconds(props.sessionDays() * 86400L)));
        db.update("DELETE FROM sessions WHERE julianday(expires_at)<julianday(?)", now());
        return token;
    }

    public User requireUser(HttpServletRequest request) {
        String token = HubSessionService.extractSessionToken(request);
        if (token == null) throw new HubApiException(HttpStatus.UNAUTHORIZED, "Требуется вход");
        User user = first(db.query("""
                SELECT u.* FROM sessions s JOIN users u ON u.id=s.user_id
                WHERE s.id=? AND julianday(s.expires_at)>=julianday(?)
                """, USER, HubSecrets.hashToken(token), now()));
        if (user == null) throw new HubApiException(HttpStatus.UNAUTHORIZED, "Сессия истекла, войдите снова");
        db.update("UPDATE users SET last_seen_at=? WHERE id=? AND (last_seen_at IS NULL OR julianday(last_seen_at)<julianday(?))",
                now(), user.id(), date(Instant.now().minusSeconds(300)));
        return user;
    }

    public HubSessionService.UserCredentials credentials(User user) {
        return new HubSessionService.UserCredentials(user.id(), user.username(), new HubSecrets(props.hubSecretKey()).decrypt(user.passwordEnc()), user.isAdmin());
    }

    public void logout(String token) {
        if (token != null) db.update("DELETE FROM sessions WHERE id=?", HubSecrets.hashToken(token));
    }

    Invite invite(String code) {
        return first(db.query("SELECT id,note,expires_at,used_at FROM invites WHERE code=?", (r, n) ->
                new Invite(r.getLong(1), r.getString(2), r.getString(3), r.getString(4)), code));
    }

    public List<InviteOut> listInvites() {
        Instant current = Instant.now();
        String since = date(current.minusSeconds(30L * 86400));
        return db.query("""
                SELECT i.*,u.nd_username AS used_username FROM invites i LEFT JOIN users u ON u.id=i.used_by
                WHERE (i.used_at IS NULL AND julianday(i.expires_at)>=julianday(?)) OR julianday(i.used_at)>=julianday(?)
                ORDER BY i.id DESC
                """, inviteMapper(current), since, since);
    }

    public InviteOut createInvite(long adminUserId, String note, Integer days) {
        Instant current = Instant.now();
        while (true) {
            var code = new StringBuilder(8);
            for (int i = 0; i < 8; i++) code.append(INVITE_ALPHABET.charAt(RANDOM.nextInt(INVITE_ALPHABET.length())));
            var rows = db.query("""
                    INSERT INTO invites(code,note,created_by,created_at,expires_at) VALUES(?,?,?,?,?)
                    ON CONFLICT(code) DO NOTHING RETURNING *, NULL AS used_username
                    """, inviteMapper(current), code.toString(), note.strip(), adminUserId, date(current),
                    date(current.plusSeconds((days == null ? props.inviteDays() : days) * 86400L)));
            if (!rows.isEmpty()) return rows.getFirst();
        }
    }

    public void deleteInvite(long inviteId) {
        if (db.update("DELETE FROM invites WHERE id=? AND used_at IS NULL", inviteId) == 1) return;
        if (db.queryForObject("SELECT count(*) FROM invites WHERE id=?", Integer.class, inviteId) == 0) {
            throw new HubApiException(HttpStatus.NOT_FOUND, "Нет такого приглашения");
        }
        throw new HubApiException(HttpStatus.CONFLICT, "Приглашение уже использовано");
    }

    private static RowMapper<InviteOut> inviteMapper(Instant current) {
        return (r, n) -> {
            String code = r.getString("code"), expiresAt = r.getString("expires_at"), usedAt = r.getString("used_at");
            String status = usedAt != null ? "used" : instant(expiresAt).isBefore(current) ? "expired" : "active";
            return new InviteOut(r.getLong("id"), code.length() == 8 ? code.substring(0, 4) + "-" + code.substring(4) : code,
                    r.getString("note"), status, isoDate(r.getString("created_at")), isoDate(expiresAt), isoDate(usedAt), r.getString("used_username"));
        };
    }

    private static String isoDate(String value) { return value == null ? null : value.replace(' ', 'T'); }

    private static final String ADMIN_USER_SQL = """
            SELECT u.id, u.nd_username, u.is_admin, u.created_at, u.last_seen_at, u.google_email, u.email,
                   (SELECT i.note FROM invites i WHERE i.used_by = u.id ORDER BY i.id ASC LIMIT 1) AS invite_note
            FROM users u
            """;

    private static final RowMapper<AdminUserOut> ADMIN_USER_MAPPER = (r, n) -> new AdminUserOut(
            r.getLong("id"),
            r.getString("nd_username"),
            r.getBoolean("is_admin"),
            isoDate(r.getString("created_at")),
            isoDate(r.getString("last_seen_at")),
            r.getString("google_email"),
            r.getString("email"),
            r.getString("invite_note")
    );

    public List<AdminUserOut> listAdminUsers() {
        return db.query(ADMIN_USER_SQL + " ORDER BY u.id ASC", ADMIN_USER_MAPPER);
    }

    public AdminUserOut findAdminUser(long userId) {
        AdminUserOut found = first(db.query(ADMIN_USER_SQL + " WHERE u.id = ?", ADMIN_USER_MAPPER, userId));
        if (found == null) throw new HubApiException(HttpStatus.NOT_FOUND, "Нет такого пользователя");
        return found;
    }

    EmailCode emailCode(String email) {
        return first(db.query("SELECT id,code_hash,expires_at,attempts FROM email_codes WHERE email=? AND used_at IS NULL ORDER BY id DESC LIMIT 1",
                (r, n) -> new EmailCode(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4)), email));
    }

    static <T> T first(List<T> values) { return values.isEmpty() ? null : values.getFirst(); }
    public static String now() { return date(Instant.now()); }
    public static String date(Instant value) { return DATE.format(LocalDateTime.ofInstant(value, ZoneOffset.UTC)); }
    static Instant instant(String value) { return LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC); }
}
