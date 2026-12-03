package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.security.HubSecrets;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static ru.nomute.server.service.AccountStoreService.*;

@Service
public class AuthService {
    public record SignedIn(User user, String token, String password) {}
    private record Attempt(String name, long until) {}
    private final AccountStoreService store;
    private final NoMuteProperties props;
    private final NavidromeAdminClient navidrome;
    private final GoogleTokenVerifier google;
    private final SmtpMailService mail;
    private final Map<Object, Attempt> attempts = new HashMap<>();
    private final Deque<Long> failures = new ArrayDeque<>();
    // shortcut: a crash during remote provisioning needs manual code recovery; add durable provisioning before multi-instance rollout.
    private final ReentrantLock registrationLock = new ReentrantLock();
    private static final SecureRandom RANDOM = new SecureRandom();

    public AuthService(AccountStoreService store, NoMuteProperties props, NavidromeAdminClient navidrome,
                       GoogleTokenVerifier google, SmtpMailService mail) {
        this.store = store;
        this.props = props;
        this.navidrome = navidrome;
        this.google = google;
        this.mail = mail;
    }

    public Map<String, Object> options() {
        var out = new LinkedHashMap<String, Object>();
        out.put("invites", true);
        out.put("email_signup", mail.configured());
        out.put("google_client_id", props.googleClientId().isBlank() ? null : props.googleClientId());
        out.put("music_url", Objects.requireNonNullElse(props.publicMusicUrl(), ""));
        return out;
    }

    public Map<String, Object> me(User user) {
        var out = new LinkedHashMap<String, Object>();
        out.put("id", user.id());
        out.put("username", user.username());
        out.put("is_admin", user.isAdmin());
        out.put("public_music_url", Objects.requireNonNullElse(props.publicMusicUrl(), ""));
        out.put("public_hub_url", Objects.requireNonNullElse(props.publicHubUrl(), ""));
        out.put("google_email", user.googleEmail());
        out.put("email", user.email());
        return out;
    }

    public SignedIn passwordLogin(String login, String password) {
        String username = login.strip();
        if (username.contains("@")) {
            User user = store.byEmail(normalizeEmail(username));
            if (user != null) username = user.username();
        }
        // SQLite NOCASE folds ASCII only, as Navidrome does.
        String name = asciiLower(username);
        Object attempt = new Object();
        synchronized (attempts) {
            long now = System.nanoTime();
            attempts.values().removeIf(a -> a.until() != Long.MAX_VALUE && a.until() <= now);
            if (attempts.size() >= 120 || attempts.values().stream().filter(a -> a.name().equals(name)).count() >= 3) {
                throw error(429, "Слишком много попыток входа. Попробуйте через 30 секунд.");
            }
            attempts.put(attempt, new Attempt(name, Long.MAX_VALUE));
        }
        boolean failed = false;
        try { return login(username, password); }
        catch (HubApiException ex) { failed = ex.status() == HttpStatus.UNAUTHORIZED; throw ex; }
        finally {
            synchronized (attempts) {
                if (failed) attempts.put(attempt, new Attempt(name, System.nanoTime() + Duration.ofSeconds(30).toNanos()));
                else attempts.remove(attempt);
            }
        }
    }

    private SignedIn login(String username, String password) {
        var identity = navidrome.authenticate(username, password);
        return store.transaction(() -> {
            User user = store.saveLogin(identity.username(), secrets().encrypt(password), identity.admin());
            return new SignedIn(user, store.session(user), password);
        });
    }

    public SignedIn register(String code, String username, String password) {
        return locked(() -> registerInvite(code, username, password, null));
    }

    private SignedIn registerInvite(String code, String name, String password, JsonNode claims) {
        checkRate();
        String username = name.strip();
        validateAccount(username, password);
        Invite invite = store.invite(code.toUpperCase(Locale.ROOT).replaceAll("[^0-9A-Z]", ""));
        if (invite == null || invite.usedAt() != null || instant(invite.expiresAt()).isBefore(Instant.now())) {
            throw fail("Код приглашения не подходит: проверьте его или попросите новый");
        }
        checkNameFree(username);
        if (claims != null) checkGoogleFree(claims, null);
        String reservedAt = now();
        if (store.db.update("UPDATE invites SET used_at=? WHERE id=? AND used_at IS NULL", reservedAt, invite.id()) != 1) {
            throw fail("Код приглашения уже использован");
        }
        boolean complete = false;
        try {
            navidrome.createUser(username, password, Objects.requireNonNullElse(invite.note(), username));
            var identity = navidrome.authenticate(username, password);
            SignedIn result = store.transaction(() -> {
                User user = store.saveLogin(identity.username(), secrets().encrypt(password), identity.admin());
                if (claims != null) setGoogle(user, claims);
                store.db.update("UPDATE invites SET used_by=? WHERE id=?", user.id(), invite.id());
                return new SignedIn(store.user(user.id()), store.session(user), password);
            });
            complete = true;
            return result;
        } catch (DataIntegrityViolationException ex) { throw nameTaken(); }
        finally {
            if (!complete) store.db.update("UPDATE invites SET used_at=NULL WHERE id=? AND used_at=? AND used_by IS NULL", invite.id(), reservedAt);
        }
    }

    public int sendEmailCode(String rawEmail) {
        checkEmailSignup();
        String email = normalizeEmail(rawEmail);
        if (email.length() > 320 || !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw error(400, "Проверьте адрес почты");
        String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        long id = locked(() -> store.transaction(() -> {
            checkEmailFree(email);
            Instant current = Instant.now();
            var recent = store.db.queryForList("SELECT created_at FROM email_codes WHERE email=? AND julianday(created_at)>=julianday(?) ORDER BY julianday(created_at) DESC",
                    String.class, email, date(current.minusSeconds(3600)));
            if (!recent.isEmpty()) {
                long wait = 60 - Duration.between(instant(recent.getFirst()), current).getSeconds();
                if (wait > 0) throw error(429, "Письмо уже отправлено. Новое можно запросить через " + wait + " с");
            }
            if (recent.size() >= 5) throw error(429, "Слишком много писем на этот адрес. Попробуйте через час");
            int today = store.db.queryForObject("SELECT count(*) FROM email_codes WHERE julianday(created_at)>=julianday(?)", Integer.class, date(current.minusSeconds(86400)));
            if (today >= props.emailDailyLimit()) throw error(503, "Сегодня сервер уже отправил все письма. Попробуйте завтра");
            store.db.update("UPDATE email_codes SET used_at=? WHERE email=? AND used_at IS NULL", now(), email);
            return store.db.queryForObject("INSERT INTO email_codes(email,code_hash,created_at,expires_at) VALUES(?,?,?,?) RETURNING id", Long.class,
                    email, codeHash(email, code), now(), date(current.plusSeconds(props.emailCodeMinutes() * 60L)));
        }));
        try { mail.sendCode(email, code); }
        catch (RuntimeException ex) {
            store.db.update("DELETE FROM email_codes WHERE id=?", id);
            throw error(502, "Не удалось отправить письмо. Проверьте адрес или попробуйте позже");
        }
        return 60;
    }

    public SignedIn registerByEmail(String rawEmail, String code, String rawName, String password) {
        return locked(() -> {
            checkEmailSignup();
            checkRate();
            String email = normalizeEmail(rawEmail), username = rawName.strip();
            validateAccount(username, password);
            EmailCode row = store.emailCode(email);
            if (row == null || instant(row.expiresAt()).isBefore(Instant.now())) throw fail("Код устарел или уже использован: запросите новое письмо");
            if (!MessageDigest.isEqual(row.hash().getBytes(StandardCharsets.US_ASCII), codeHash(email, code.replaceAll("[^0-9]", "")).getBytes(StandardCharsets.US_ASCII))) {
                int left = 5 - row.attempts() - 1;
                store.db.update("UPDATE email_codes SET attempts=attempts+1,used_at=? WHERE id=? AND used_at IS NULL", left <= 0 ? now() : null, row.id());
                throw fail(left > 0 ? "Неверный код: осталось попыток — " + left : "Неверный код. Запросите новое письмо");
            }
            checkEmailFree(email);
            checkNameFree(username);
            String reservedAt = now();
            if (store.db.update("UPDATE email_codes SET used_at=? WHERE id=? AND used_at IS NULL", reservedAt, row.id()) != 1) throw fail("Код уже использован: запросите новое письмо");
            boolean complete = false;
            try {
                navidrome.createUser(username, password, username);
                var identity = navidrome.authenticate(username, password);
                SignedIn result = store.transaction(() -> {
                    User user = store.saveLogin(identity.username(), secrets().encrypt(password), identity.admin());
                    store.db.update("UPDATE users SET email=? WHERE id=?", email, user.id());
                    return new SignedIn(store.user(user.id()), store.session(user), password);
                });
                complete = true;
                return result;
            } catch (DataIntegrityViolationException ex) { throw nameTaken(); }
            finally {
                if (!complete) store.db.update("UPDATE email_codes SET used_at=NULL WHERE id=? AND used_at=?", row.id(), reservedAt);
            }
        });
    }

    public SignedIn googleLogin(String idToken, String code, String username) {
        JsonNode claims = google.verify(idToken);
        return locked(() -> {
            User user = store.byGoogle(claims.path("sub").asText());
            if (user != null) {
                String password = secrets().decrypt(user.passwordEnc());
                try { return login(user.username(), password); }
                catch (HubApiException ex) {
                    if (ex.status() == HttpStatus.UNAUTHORIZED) throw error(401, "Пароль аккаунта сменили в Navidrome: войдите паролем и привяжите Google снова");
                    throw ex;
                }
            }
            if (code == null || code.isEmpty()) throw error(409, "Этот Google-аккаунт ещё не привязан. Введите код приглашения, а если аккаунт уже есть — войдите паролем и привяжите Google в настройках");
            String name = username == null ? "" : username.strip();
            if (name.isEmpty()) {
                name = claims.path("email").asText("").split("@", -1)[0].toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}_.-]", "");
                name = name.codePoints().limit(32).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
                if (name.codePointCount(0, name.length()) < 2) name = "user" + String.format(Locale.ROOT, "%04d", RANDOM.nextInt(10000));
            }
            return registerInvite(code, name, HubSecrets.newSessionToken().substring(0, 16), claims);
        });
    }

    public User linkGoogle(User user, String idToken) {
        JsonNode claims = google.verify(idToken);
        return locked(() -> {
            checkGoogleFree(claims, user);
            try { setGoogle(user, claims); }
            catch (DataIntegrityViolationException ex) { checkGoogleFree(claims, user); throw error(409, "Этот Google-аккаунт уже привязан"); }
            return store.user(user.id());
        });
    }

    public User unlinkGoogle(User user) {
        store.db.update("UPDATE users SET google_sub=NULL,google_email=NULL WHERE id=?", user.id());
        return store.user(user.id());
    }

    private void setGoogle(User user, JsonNode claims) {
        store.db.update("UPDATE users SET google_sub=?,google_email=? WHERE id=?", claims.path("sub").asText(), claims.hasNonNull("email") ? claims.path("email").asText() : null, user.id());
    }
    private void checkGoogleFree(JsonNode claims, User user) {
        User other = store.byGoogle(claims.path("sub").asText());
        if (other != null && (user == null || user.id() != other.id())) throw error(409, "Этот Google-аккаунт уже привязан к пользователю «" + other.username() + "»");
    }
    private void checkNameFree(String name) { if (store.byName(name) != null) throw nameTaken(); }
    private void checkEmailFree(String email) { if (store.byEmail(email) != null) throw error(409, "С этой почтой аккаунт уже есть — войдите в него"); }
    private void checkEmailSignup() { if (!mail.configured()) throw error(404, "Регистрация по почте на этом сервере не настроена"); }
    private void checkRate() {
        long cutoff = System.nanoTime() - Duration.ofSeconds(600).toNanos();
        while (!failures.isEmpty() && failures.getFirst() < cutoff) failures.removeFirst();
        if (failures.size() >= 30) throw error(429, "Слишком много попыток. Подождите несколько минут");
    }
    private HubApiException fail(String message) { failures.add(System.nanoTime()); return error(400, message); }
    private static void validateAccount(String name, String password) {
        if (!name.matches("[\\p{L}\\p{N}_.-]+") || name.codePointCount(0, name.length()) < 2 || name.codePointCount(0, name.length()) > 32) {
            throw error(400, "Имя: от 2 до 32 букв или цифр, можно «.», «_», «-», без пробелов");
        }
        if (password.codePointCount(0, password.length()) < 6) throw error(400, "Пароль — не короче 6 символов");
    }
    private <T> T locked(Supplier<T> work) {
        registrationLock.lock();
        try { return work.get(); } finally { registrationLock.unlock(); }
    }
    private HubSecrets secrets() { return new HubSecrets(props.hubSecretKey()); }
    private String codeHash(String email, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(props.hubSecretKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((email + ":" + code).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException ex) { throw new IllegalStateException(ex); }
    }
    private static String normalizeEmail(String email) { return email.strip().toLowerCase(Locale.ROOT); }
    private static String asciiLower(String value) {
        var result = new StringBuilder(value);
        for (int i = 0; i < result.length(); i++) if (result.charAt(i) >= 'A' && result.charAt(i) <= 'Z') result.setCharAt(i, (char) (result.charAt(i) + 32));
        return result.toString();
    }
    private static HubApiException error(int status, String detail) { return new HubApiException(HttpStatus.valueOf(status), detail); }
    private static HubApiException nameTaken() { return error(409, "Это имя уже занято, выберите другое"); }
}
