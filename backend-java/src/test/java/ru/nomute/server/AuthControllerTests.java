package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.controller.*;
import ru.nomute.server.security.HubSecrets;
import ru.nomute.server.service.*;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthControllerTests {
    @TempDir Path temp;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static KeyPair rsa;
    private HttpServer upstream;
    private ExecutorService httpThreads;
    private final Map<String, String> passwords = new ConcurrentHashMap<>();
    private final Map<String, String> displayNames = new ConcurrentHashMap<>();
    private final AtomicInteger passwordCalls = new AtomicInteger();
    private final AtomicInteger proxyCalls = new AtomicInteger();
    private final AtomicInteger adminLogins = new AtomicInteger();
    private final AtomicInteger keyFetches = new AtomicInteger();
    private volatile boolean rejectAdmin;
    private volatile boolean rejectBearer;
    private volatile boolean failNative;
    private JdbcTemplate db;
    private AccountStoreService store;
    private AuthService auth;
    private SmtpMailService mail;
    private NavidromeAdminClient nd;
    private GoogleTokenVerifier google;
    private NoMuteProperties props;
    private MockMvc mvc;
    private String base;

    @BeforeAll
    static void keyPair() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        rsa = generator.generateKeyPair();
    }

    @BeforeEach
    void setup() throws Exception {
        passwords.put("Admin", "adminpw");
        passwords.put("Boris", "borispw");
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpThreads = Executors.newVirtualThreadPerTaskExecutor();
        upstream.setExecutor(httpThreads);
        upstream.createContext("/", this::upstream);
        upstream.start();
        base = "http://127.0.0.1:" + upstream.getAddress().getPort();
        props = AuthMigrationTests.properties(Map.of("navidrome-url", base, "python-hub-url", base,
                "navidrome-admin-user", "Admin", "navidrome-admin-password", "adminpw", "google-client-id", "test-client",
                "public-music-url", "https://music.example.com", "public-hub-url", "https://server.example.com"));
        db = AuthMigrationTests.database(temp.resolve("nomute.db"));
        store = new AccountStoreService(db, props);
        nd = new NavidromeAdminClient(props, JSON);
        google = new GoogleTokenVerifier(props.googleClientId(), JSON, URI.create(base + "/certs"), HttpClient.newHttpClient());
        mail = mock(SmtpMailService.class);
        when(mail.configured()).thenReturn(true);
        auth = new AuthService(store, props, nd, google, mail);
        mvc = mvc(auth, props, true);
    }

    private MockMvc mvc(AuthService service, NoMuteProperties config, boolean local) {
        var sessions = new HubSessionService(config, JSON, store);
        var controllers = new ArrayList<Object>(List.of(new InternalSessionController(sessions), new HubProxyController(config)));
        if (local) controllers.add(new AuthController(service, store, config));
        return MockMvcBuilders.standaloneSetup(controllers.toArray()).setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @AfterEach
    void stop() {
        upstream.stop(0);
        httpThreads.close();
    }

    private void upstream(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/certs")) {
                keyFetches.incrementAndGet();
                var pub = (RSAPublicKey) rsa.getPublic();
                ex.getResponseHeaders().set("Cache-Control", "max-age=3600");
                respond(ex, 200, Map.of("keys", List.of(Map.of("kty", "RSA", "kid", "test-key", "alg", "RS256", "use", "sig",
                        "n", b64(unsigned(pub.getModulus())), "e", b64(unsigned(pub.getPublicExponent()))))));
            } else if (path.startsWith("/rest/")) {
                passwordCalls.incrementAndGet();
                var p = query(ex.getRequestURI().getRawQuery());
                String name = canonical(p.getOrDefault("u", ""));
                String password = passwords.get(name);
                String hash = password == null ? "" : HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest((password + p.get("s")).getBytes(StandardCharsets.UTF_8)));
                if (!hash.equals(p.get("t"))) respond(ex, 200, Map.of("subsonic-response", Map.of("status", "failed", "error", Map.of("code", 40))));
                else respond(ex, 200, Map.of("subsonic-response", Map.of("status", "ok", "user", Map.of("username", name, "adminRole", name.equals("Admin")))));
            } else if (path.equals("/auth/login")) {
                adminLogins.incrementAndGet();
                respond(ex, rejectAdmin ? 401 : 200, Map.of("token", "admin-jwt"));
            } else if (path.equals("/api/user")) {
                if (rejectBearer) { respond(ex, 401, Map.of()); return; }
                if (failNative) { respond(ex, 503, Map.of()); return; }
                assertEquals("Bearer admin-jwt", ex.getRequestHeaders().getFirst("X-ND-Authorization"));
                if (ex.getRequestMethod().equals("GET")) {
                    respond(ex, 200, passwords.keySet().stream().map(n -> Map.of("id", "nd-" + n, "userName", n)).toList());
                } else {
                    JsonNode body = JSON.readTree(ex.getRequestBody());
                    String name = body.path("userName").asText();
                    if (passwords.containsKey(canonical(name))) respond(ex, 400, Map.of("errors", Map.of("userName", "ra.validation.unique")));
                    else {
                        assertFalse(body.path("isAdmin").asBoolean());
                        passwords.put(name, body.path("password").asText());
                        displayNames.put(name, body.path("name").asText());
                        respond(ex, 200, Map.of("id", "nd-" + name));
                    }
                }
            } else if (path.startsWith("/api/auth/") || path.equals("/internal/session")) {
                proxyCalls.incrementAndGet();
                respond(ex, 200, path.equals("/internal/session")
                        ? Map.of("id", 99, "username", "Legacy", "password", "legacy-password", "is_admin", false)
                        : Map.of("legacy", true));
            } else respond(ex, 404, Map.of());
        } catch (Exception exn) { throw new IOException(exn); }
        finally { ex.close(); }
    }

    @Test
    void loginCanonicalEmailCookieAndLogout() throws Exception {
        mvc.perform(get("/api/auth/options")).andExpect(status().isOk()).andExpect(jsonPath("$.invites").value(true))
                .andExpect(jsonPath("$.email_signup").value(true)).andExpect(jsonPath("$.google_client_id").value("test-client"))
                .andExpect(jsonPath("$.music_url").value("https://music.example.com"));
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail").value("Требуется вход"));
        var login = postJson("/login", Map.of("username", " aDmIn ", "password", "adminpw"));
        assertEquals(200, login.getResponse().getStatus());
        assertEquals("Admin", json(login).path("username").asText());
        assertTrue(json(login).path("is_admin").asBoolean());
        assertFalse(json(login).has("password"));
        String cookie = login.getResponse().getHeader("Set-Cookie");
        for (String flag : List.of("HttpOnly", "SameSite=Lax", "Path=/", "Max-Age=5184000")) assertTrue(cookie.contains(flag), cookie);
        assertFalse(cookie.contains("Secure"));
        Cookie session = cookie(login);
        mvc.perform(get("/api/auth/me").cookie(session)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        db.update("UPDATE users SET email='admin@example.com' WHERE nd_username='Admin'");
        var byEmail = postJson("/login", Map.of("username", " ADMIN@EXAMPLE.COM ", "password", "adminpw"));
        assertEquals(json(login).path("id"), json(byEmail).path("id"));
        mvc.perform(post("/api/auth/login").header("X-Forwarded-Proto", "https").contentType("application/json")
                .content(JSON.writeValueAsString(Map.of("username", "ADMIN", "password", "adminpw"))))
                .andExpect(status().isOk()).andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Secure")));
        mvc.perform(post("/api/auth/logout").cookie(session)).andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));
        mvc.perform(get("/api/auth/me").cookie(session)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").cookie(cookie(byEmail))).andExpect(status().isOk());
        db.update("UPDATE sessions SET expires_at='2000-01-01 00:00:00.000000'");
        mvc.perform(get("/api/auth/me").cookie(cookie(byEmail))).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Сессия истекла, войдите снова"));
        mvc.perform(post("/api/auth/logout")).andExpect(status().isOk());
    }

    @Test
    void failedPasswordsAreLimitedAcrossAsciiCaseAndEmail() throws Exception {
        var login = postJson("/login", Map.of("username", "Admin", "password", "adminpw"));
        db.update("UPDATE users SET email='admin@example.com'");
        for (String name : List.of("Admin", "ADMIN", "admin@example.com")) {
            assertEquals(401, postJson("/login", Map.of("username", name, "password", "wrong")).getResponse().getStatus());
        }
        int calls = passwordCalls.get();
        var limited = postJson("/login", Map.of("username", "admin", "password", "adminpw"));
        assertEquals(429, limited.getResponse().getStatus());
        assertEquals("30", limited.getResponse().getHeader("Retry-After"));
        assertEquals(calls, passwordCalls.get());
        mvc.perform(get("/api/auth/me").cookie(cookie(login))).andExpect(status().isOk());
        assertEquals(200, postJson("/login", Map.of("username", "boris", "password", "borispw")).getResponse().getStatus());
    }

    @Test
    void activeLoginsAndGlobalFailuresAreLimitedAndSuccessDoesNotSpendBudget() throws Exception {
        var mockNd = mock(NavidromeAdminClient.class);
        var service = new AuthService(store, props, mockNd, google, mail);
        when(mockNd.authenticate(anyString(), anyString())).thenThrow(new HubApiException(HttpStatus.UNAUTHORIZED, "bad"));
        for (int i = 0; i < 120; i++) {
            String name = "name" + i;
            assertEquals(401, assertThrows(HubApiException.class, () -> service.passwordLogin(name, "wrong")).status().value());
        }
        assertEquals(429, assertThrows(HubApiException.class, () -> service.passwordLogin("next", "wrong")).status().value());
        verify(mockNd, times(120)).authenticate(anyString(), anyString());
        var active = new AuthService(store, props, mockNd, google, mail);
        var entered = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new NavidromeAdminClient.Identity("Busy", false);
        }).when(mockNd).authenticate(anyString(), anyString());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 3; i++) futures.add(pool.submit(() -> active.passwordLogin("busy", "secret1")));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(429, assertThrows(HubApiException.class, () -> active.passwordLogin("BUSY", "secret1")).status().value());
            } finally { release.countDown(); }
            for (var future : futures) future.get(5, TimeUnit.SECONDS);
        }
        for (int i = 0; i < 4; i++) active.passwordLogin("busy", "secret1");
        assertEquals(1, db.queryForObject("SELECT count(*) FROM users", Integer.class));
    }

    @Test
    void invitationValidationFailureRecoveryAndConcurrentUse() throws Exception {
        invite("ABCDEFGH", "Анна");
        for (Map<String, String> body : List.of(
                Map.of("code", "wrong", "username", "Anna", "password", "secret1"),
                Map.of("code", "ABCDEFGH", "username", "bad name", "password", "secret1"),
                Map.of("code", "ABCDEFGH", "username", "Anna", "password", "123"))) {
            assertEquals(400, postJson("/register", body).getResponse().getStatus());
        }
        assertEquals(409, register("ABCDEFGH", "BORIS").getResponse().getStatus());
        failNative = true;
        assertEquals(502, register("ABCDEFGH", "Anna").getResponse().getStatus());
        failNative = false;
        rejectAdmin = true;
        nd = new NavidromeAdminClient(props, JSON);
        mvc = mvc(new AuthService(store, props, nd, google, mail), props, true);
        assertEquals(502, register("ABCDEFGH", "Anna").getResponse().getStatus());
        rejectAdmin = false;
        var registered = register(" abcd efgh ", "Вера");
        assertEquals(200, registered.getResponse().getStatus());
        assertEquals("Анна", displayNames.get("Вера"));
        assertNotNull(db.queryForObject("SELECT used_by FROM invites WHERE code='ABCDEFGH'", Long.class));
        assertEquals(400, register("ABCDEFGH", "Other").getResponse().getStatus());
        invite("EXPIRED1", "");
        db.update("UPDATE invites SET expires_at='2000-01-01 00:00:00.000000' WHERE code='EXPIRED1'");
        assertEquals(400, register("EXPIRED1", "Expired").getResponse().getStatus());
        invite("RACECODE", "");
        MockMvc secondInstance = mvc(new AuthService(store, props, nd, google, mail), props, true);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> register("RACECODE", "First").getResponse().getStatus());
            var second = pool.submit(() -> secondInstance.perform(post("/api/auth/register").contentType("application/json")
                    .content(JSON.writeValueAsBytes(Map.of("code", "RACECODE", "username", "Second", "password", "secret1"))))
                    .andReturn().getResponse().getStatus());
            var results = new ArrayList<>(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)));
            Collections.sort(results);
            assertEquals(List.of(200, 400), results);
        }
        assertEquals(2, db.queryForObject("SELECT count(*) FROM users", Integer.class));
    }

    @Test
    void inviteGuessingStopsAfterThirtyErrors() throws Exception {
        for (int i = 0; i < 30; i++) assertEquals(400, register("WRONG", "User").getResponse().getStatus());
        assertEquals(429, register("WRONG", "User").getResponse().getStatus());
    }

    @Test
    void emailSignupNormalizesChecksHmacAndKeepsCodeOnInvalidInput() throws Exception {
        assertEquals(200, postJson("/email/code", Map.of("email", " Anna@Example.com ")).getResponse().getStatus());
        String code = sentCode("anna@example.com");
        String hash = db.queryForObject("SELECT code_hash FROM email_codes", String.class);
        assertEquals(64, hash.length());
        assertFalse(hash.contains(code));
        assertEquals(400, emailRegister("anna@example.com", wrong(code), "Anna", "secret1").getResponse().getStatus());
        assertEquals(1, db.queryForObject("SELECT attempts FROM email_codes", Integer.class));
        assertEquals(400, emailRegister("anna@example.com", code, "bad name", "secret1").getResponse().getStatus());
        assertEquals(400, emailRegister("anna@example.com", code, "Anna", "123").getResponse().getStatus());
        assertEquals(409, emailRegister("anna@example.com", code, "BORIS", "secret1").getResponse().getStatus());
        var result = emailRegister("ANNA@example.com", code.substring(0, 3) + " " + code.substring(3), "Анна", "secret1");
        assertEquals(200, result.getResponse().getStatus());
        assertEquals("anna@example.com", json(result).path("email").asText());
        assertEquals(200, postJson("/login", Map.of("username", " ANNA@EXAMPLE.COM ", "password", "secret1")).getResponse().getStatus());
        assertEquals(400, emailRegister("anna@example.com", code, "Anna2", "secret1").getResponse().getStatus());
        assertEquals(409, postJson("/email/code", Map.of("email", "anna@example.com")).getResponse().getStatus());
    }

    @Test
    void emailLimitsExpiryWrongAttemptsAndDeliveryFailure() throws Exception {
        for (String bad : List.of("", "anna", "anna@", "@example.com", "an na@example.com")) {
            assertEquals(400, postJson("/email/code", Map.of("email", bad)).getResponse().getStatus());
        }
        postJson("/email/code", Map.of("email", "a@example.com"));
        String first = sentCode("a@example.com");
        assertEquals(429, postJson("/email/code", Map.of("email", "a@example.com")).getResponse().getStatus());
        ageEmails();
        assertEquals(200, postJson("/email/code", Map.of("email", "a@example.com")).getResponse().getStatus());
        String second = sentCode("a@example.com");
        assertEquals(400, emailRegister("a@example.com", first.equals(second) ? wrong(second) : first, "User", "secret1").getResponse().getStatus());
        for (int i = 0; i < 4; i++) emailRegister("a@example.com", wrong(second), "User", "secret1");
        assertEquals(400, emailRegister("a@example.com", second, "User", "secret1").getResponse().getStatus());
        for (int i = 0; i < 3; i++) { ageEmails(); assertEquals(200, postJson("/email/code", Map.of("email", "a@example.com")).getResponse().getStatus()); }
        ageEmails();
        assertEquals(429, postJson("/email/code", Map.of("email", "a@example.com")).getResponse().getStatus());
        postJson("/email/code", Map.of("email", "b@example.com"));
        String expired = sentCode("b@example.com");
        db.update("UPDATE email_codes SET expires_at='2000-01-01 00:00:00.000000' WHERE email='b@example.com'");
        assertEquals(400, emailRegister("b@example.com", expired, "User", "secret1").getResponse().getStatus());
        doThrow(new IllegalStateException("SMTP unavailable")).when(mail).sendCode(eq("c@example.com"), anyString());
        assertEquals(502, postJson("/email/code", Map.of("email", "c@example.com")).getResponse().getStatus());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM email_codes WHERE email='c@example.com'", Integer.class));
        doNothing().when(mail).sendCode(eq("c@example.com"), anyString());
        assertEquals(200, postJson("/email/code", Map.of("email", "c@example.com")).getResponse().getStatus());
        var limitedProps = AuthMigrationTests.properties(Map.of("email-daily-limit", 7));
        var limited = new AuthService(store, limitedProps, nd, google, mail);
        assertEquals(503, assertThrows(HubApiException.class, () -> limited.sendEmailCode("d@example.com")).status().value());
        when(mail.configured()).thenReturn(false);
        assertEquals(404, postJson("/email/code", Map.of("email", "e@example.com")).getResponse().getStatus());
        assertEquals(404, emailRegister("e@example.com", "123456", "User", "secret1").getResponse().getStatus());
    }

    @Test
    void googleRegistrationLoginLinkUnlinkAndChangedPassword() throws Exception {
        String token = token(Map.of());
        assertEquals(409, postJson("/google", Map.of("id_token", token)).getResponse().getStatus());
        invite("GOOGLE01", "");
        var registered = postJson("/google", Map.of("id_token", token, "code", "GOOGLE01"));
        assertEquals(200, registered.getResponse().getStatus());
        assertEquals("anna", json(registered).path("username").asText());
        assertEquals("anna@example.com", json(registered).path("google_email").asText());
        assertEquals(passwords.get("anna"), json(registered).path("password").asText());
        var again = postJson("/google", Map.of("id_token", token));
        assertEquals(json(registered).path("id"), json(again).path("id"));
        assertEquals(json(registered).path("password"), json(again).path("password"));
        Cookie admin = cookie(postJson("/login", Map.of("username", "Admin", "password", "adminpw")));
        mvc.perform(post("/api/auth/google/link").cookie(admin).contentType("application/json").content(JSON.writeValueAsString(Map.of("id_token", token))))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/auth/google/link").cookie(cookie(registered))).andExpect(status().isOk()).andExpect(jsonPath("$.google_email").isEmpty());
        assertEquals(409, postJson("/google", Map.of("id_token", token)).getResponse().getStatus());
        mvc.perform(post("/api/auth/google/link").cookie(admin).contentType("application/json").content(JSON.writeValueAsString(Map.of("id_token", token))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.google_email").value("anna@example.com"));
        assertEquals("Admin", json(postJson("/google", Map.of("id_token", token))).path("username").asText());
        passwords.put("Admin", "changed");
        var changed = postJson("/google", Map.of("id_token", token));
        assertEquals(401, changed.getResponse().getStatus());
        assertTrue(json(changed).path("detail").asText().contains("привяжите Google снова"));
        assertEquals(1, keyFetches.get());
        mvc.perform(post("/api/auth/google/link").contentType("application/json").content(JSON.writeValueAsString(Map.of("id_token", token)))).andExpect(status().isUnauthorized());
    }

    @Test
    void googleRejectsInvalidClaimsSignatureAlgorithmAndMalformedTokens() throws Exception {
        invite("GOOGLE01", "");
        List<String> rejected = new ArrayList<>(List.of("malformed", token(Map.of("aud", "other-client")),
                token(Map.of("exp", Instant.now().getEpochSecond() - 3600)), token(Map.of("iat", Instant.now().getEpochSecond() + 3600)),
                token(Map.of("iss", "https://server.example.com")), token(Map.of("email_verified", false)), token(Map.of("sub", "")),
                token(Map.of("exp", "tomorrow"))));
        String valid = token(Map.of());
        var parts = valid.split("\\.");
        rejected.add(parts[0] + "." + b64(JSON.writeValueAsBytes(Map.of("sub", "forged"))) + "." + parts[2]);
        rejected.add(b64(JSON.writeValueAsBytes(Map.of("alg", "none", "kid", "test-key"))) + "." + parts[1] + ".");
        rejected.add(b64(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "unknown"))) + "." + parts[1] + "." + parts[2]);
        for (String bad : rejected) assertEquals(401, postJson("/google", Map.of("id_token", bad, "code", "GOOGLE01")).getResponse().getStatus());
        assertNull(db.queryForObject("SELECT used_at FROM invites", String.class));
        assertEquals(1, keyFetches.get());
        assertEquals("subject", google.verify(token(Map.of("aud", List.of("other", "test-client")))).path("sub").asText());
        var disabled = new GoogleTokenVerifier("", JSON, URI.create(base + "/certs"), HttpClient.newHttpClient());
        assertEquals(404, assertThrows(HubApiException.class, () -> disabled.verify(valid)).status().value());
    }

    @Test
    void internalSessionIsKeyProtectedAndProxyRespectsMode() throws Exception {
        Cookie session = cookie(postJson("/login", Map.of("username", "Admin", "password", "adminpw")));
        mvc.perform(get("/internal/session").cookie(session)).andExpect(status().isForbidden());
        mvc.perform(get("/internal/session").cookie(session).header("X-NoMute-Internal-Key", "wrong")).andExpect(status().isForbidden());
        String key = internalKey(props.hubSecretKey());
        mvc.perform(get("/internal/session").header("X-NoMute-Internal-Key", key)).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/session").cookie(session).header("X-NoMute-Internal-Key", key)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.password").value("adminpw"));
        mvc.perform(get("/api/auth/unknown")).andExpect(status().isNotFound());
        assertEquals(0, proxyCalls.get());
        var legacyProps = AuthMigrationTests.properties(Map.of("local-auth-enabled", false, "python-hub-url", base, "internal-secret", "test-override"));
        var legacy = mvc(auth, legacyProps, false);
        MvcResult request = legacy.perform(get("/api/auth/options")).andReturn();
        legacy.perform(asyncDispatch(request)).andExpect(status().isOk()).andExpect(jsonPath("$.legacy").value(true));
        legacy.perform(get("/internal/session").header("X-NoMute-Internal-Key", key).cookie(session)).andExpect(status().isForbidden());
        legacy.perform(get("/internal/session").header("X-NoMute-Internal-Key", "test-override").cookie(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("Legacy"));
        assertEquals(2, proxyCalls.get());
    }

    @Test
    void nativeAdminClientCachesTokenRetries401AndMapsFailures() {
        assertTrue(nd.listUsers().isArray());
        nd.listUsers();
        assertEquals(1, adminLogins.get());
        rejectBearer = true;
        var rejected = assertThrows(HubApiException.class, () -> nd.createUser("New", "secret1", "New"));
        assertEquals(502, rejected.status().value());
        assertTrue(rejected.getMessage().contains("администратора"));
        assertEquals(2, adminLogins.get());
        rejectBearer = false;
        failNative = true;
        assertEquals(502, assertThrows(HubApiException.class, nd::listUsers).status().value());
    }

    @Test
    void missingAndOversizedFieldsAreRejectedBeforeSideEffects() throws Exception {
        for (String route : List.of("/login", "/register", "/email/code", "/email/register", "/google", "/google/link")) {
            assertEquals(422, postJson(route, Map.of()).getResponse().getStatus());
        }
        assertEquals(422, postJson("/email/code", Map.of("email", "a".repeat(321))).getResponse().getStatus());
        assertEquals(422, emailRegister("a@example.com", "1".repeat(17), "User", "secret1").getResponse().getStatus());
        assertEquals(0, passwordCalls.get());
        verify(mail, never()).sendCode(anyString(), anyString());
    }

    private MvcResult postJson(String path, Object body) throws Exception {
        return mvc.perform(post("/api/auth" + path).contentType("application/json").content(JSON.writeValueAsBytes(body))).andReturn();
    }
    private MvcResult register(String code, String username) throws Exception { return postJson("/register", Map.of("code", code, "username", username, "password", "secret1")); }
    private MvcResult emailRegister(String email, String code, String username, String password) throws Exception {
        return postJson("/email/register", Map.of("email", email, "code", code, "username", username, "password", password));
    }
    private void invite(String code, String note) {
        db.update("INSERT INTO invites(code,note,created_at,expires_at) VALUES(?,?,?,'2099-01-01 00:00:00.000000')", code, note, AccountStoreService.now());
    }
    private void ageEmails() {
        db.update("UPDATE email_codes SET created_at=strftime('%Y-%m-%d %H:%M:%f',created_at,'-2 minutes')");
    }
    private String sentCode(String email) {
        var codes = ArgumentCaptor.forClass(String.class);
        verify(mail, atLeastOnce()).sendCode(eq(email), codes.capture());
        return codes.getValue();
    }
    private static String wrong(String code) { return code.equals("000000") ? "111111" : "000000"; }
    private static Cookie cookie(MvcResult result) {
        String value = Objects.requireNonNull(result.getResponse().getHeader("Set-Cookie")).split(";", 2)[0].substring("hm_session=".length());
        return new Cookie("hm_session", value);
    }
    private static JsonNode json(MvcResult result) throws Exception { return JSON.readTree(result.getResponse().getContentAsByteArray()); }
    private String canonical(String name) { return passwords.keySet().stream().filter(n -> n.equalsIgnoreCase(name)).findFirst().orElse(name); }
    private static Map<String, String> query(String query) {
        var out = new HashMap<String, String>();
        for (String entry : query.split("&")) { var parts = entry.split("=", 2); out.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8)); }
        return out;
    }
    private static void respond(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }
    private static String token(Map<String, Object> overrides) throws Exception {
        var claims = new HashMap<String, Object>(Map.of("iss", "https://accounts.google.com", "aud", "test-client", "sub", "subject",
                "email", "anna@example.com", "email_verified", true, "iat", Instant.now().getEpochSecond(), "exp", Instant.now().getEpochSecond() + 3600));
        claims.putAll(overrides);
        String payload = b64(JSON.writeValueAsBytes(Map.of("alg", "RS256", "kid", "test-key"))) + "." + b64(JSON.writeValueAsBytes(claims));
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(rsa.getPrivate());
        signature.update(payload.getBytes(StandardCharsets.US_ASCII));
        return payload + "." + b64(signature.sign());
    }
    private static byte[] unsigned(BigInteger number) { byte[] bytes = number.toByteArray(); return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes; }
    private static String b64(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
    private static String internalKey(String secret) throws Exception {
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal("nomute-internal-auth-v1".getBytes(StandardCharsets.UTF_8)));
    }
}
