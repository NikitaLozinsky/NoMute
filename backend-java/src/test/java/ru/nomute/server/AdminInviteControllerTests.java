package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import ru.nomute.server.security.HubSecrets;
import ru.nomute.server.service.AccountStoreService;
import ru.nomute.server.service.NavidromeAdminClient;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AdminInviteControllerTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @MockBean NavidromeAdminClient navidrome;
    private final Cookie admin = new Cookie("hm_session", "admin-session");
    private final Cookie regular = new Cookie("hm_session", "user-session");

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws Exception {
        String data = Files.createTempDirectory("nomute-invite-tests").toString();
        registry.add("nomute.data-dir", () -> data);
        registry.add("nomute.local-auth-enabled", () -> true);
        registry.add("nomute.hub-secret-key", AuthMigrationTests::key);
        registry.add("nomute.invite-days", () -> 9);
    }

    @BeforeEach
    void setup() {
        db.update("DELETE FROM sessions");
        db.update("DELETE FROM invites");
        db.update("DELETE FROM users");
        for (int i = 1; i <= 2; i++) {
            db.update("INSERT INTO users(id,nd_username,nd_password_enc,is_admin,created_at) VALUES(?,?,?,?,?)",
                    i, i == 1 ? "Admin" : "Regular", new HubSecrets(AuthMigrationTests.key()).encrypt("password"), i == 1, AccountStoreService.now());
            db.update("INSERT INTO sessions VALUES(?,?,?,?)", HubSecrets.hashToken(i == 1 ? admin.getValue() : regular.getValue()),
                    i, AccountStoreService.now(), AccountStoreService.date(Instant.now().plusSeconds(86400)));
        }
        when(navidrome.createUser(anyString(), anyString(), anyString())).thenReturn("nd-new");
        when(navidrome.authenticate(anyString(), anyString())).thenAnswer(invocation -> new NavidromeAdminClient.Identity(invocation.getArgument(0), false));
    }

    @Test
    void requiresAdminForEveryOperation() throws Exception {
        for (var request : new org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder[]{
                get("/api/admin/invites"), post("/api/admin/invites").contentType("application/json").content("{}"),
                delete("/api/admin/invites/123")}) {
            mvc.perform(request.cookie(regular)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("Только для администратора"));
        }
        mvc.perform(get("/api/admin/invites")).andExpect(status().isUnauthorized());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM invites", Integer.class));
    }

    @Test
    void createsDefaultAndCustomExpiryAndListsFormattedStatuses() throws Exception {
        JsonNode first = create(Map.of("note", "  Анна  "));
        assertEquals("Анна", first.path("note").asText());
        assertEquals("active", first.path("status").asText());
        assertTrue(first.path("code").asText().matches("[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{4}-[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{4}"));
        assertEquals(Duration.ofDays(9), Duration.between(LocalDateTime.parse(first.path("created_at").asText()),
                LocalDateTime.parse(first.path("expires_at").asText())));
        assertTrue(first.path("used_by").isNull());
        assertTrue(first.path("used_at").isNull());
        assertEquals(1L, db.queryForObject("SELECT created_by FROM invites WHERE id=?", Long.class, first.path("id").asLong()));
        JsonNode second = create(Map.of("days", 2));
        assertEquals("", second.path("note").asText());
        assertNotEquals(first.path("code"), second.path("code"));
        assertEquals(Duration.ofDays(2), Duration.between(LocalDateTime.parse(second.path("created_at").asText()),
                LocalDateTime.parse(second.path("expires_at").asText())));
        db.update("UPDATE invites SET expires_at=? WHERE id=?", AccountStoreService.date(Instant.now().minusSeconds(86400)), first.path("id").asLong());
        db.update("UPDATE invites SET used_at=?,used_by=2 WHERE id=?", AccountStoreService.now(), second.path("id").asLong());
        MvcResult result = mvc.perform(get("/api/admin/invites").cookie(admin)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn();
        JsonNode listed = json.readTree(result.getResponse().getContentAsByteArray());
        assertEquals(second.path("id"), listed.path(0).path("id"));
        assertEquals("used", listed.path(0).path("status").asText());
        assertEquals("Regular", listed.path(0).path("used_by").asText());
        assertEquals("expired", listed.path(1).path("status").asText());
    }

    @Test
    void listingKeepsRecentUsedAndExpiredButDropsOlderRows() throws Exception {
        for (int i = 0; i < 4; i++) create(Map.of());
        var ids = db.queryForList("SELECT id FROM invites ORDER BY id", Long.class);
        String old = AccountStoreService.date(Instant.now().minusSeconds(31L * 86400));
        db.update("UPDATE invites SET expires_at=? WHERE id=?", old, ids.get(0));
        db.update("UPDATE invites SET used_at=? WHERE id=?", old, ids.get(1));
        db.update("UPDATE invites SET used_at=?,expires_at=? WHERE id=?", AccountStoreService.now(), old, ids.get(2));
        // Even an old invitation remains visible while it is active.
        db.update("UPDATE invites SET created_at=? WHERE id=?", old, ids.get(3));
        JsonNode rows = json.readTree(mvc.perform(get("/api/admin/invites").cookie(admin)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        assertEquals(2, rows.size());
        assertEquals(ids.get(3).longValue(), rows.path(0).path("id").asLong());
        assertEquals(ids.get(2).longValue(), rows.path(1).path("id").asLong());
    }

    @Test
    void deletesUnusedAndRejectsMissingOrUsedInvite() throws Exception {
        long id = create(Map.of()).path("id").asLong();
        mvc.perform(delete("/api/admin/invites/" + id).cookie(admin)).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
        mvc.perform(delete("/api/admin/invites/" + id).cookie(admin)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Нет такого приглашения"));
        id = create(Map.of()).path("id").asLong();
        db.update("UPDATE invites SET used_at=? WHERE id=?", AccountStoreService.now(), id);
        mvc.perform(delete("/api/admin/invites/" + id).cookie(admin)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Приглашение уже использовано"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM invites", Integer.class));
    }

    @Test
    void rejectsInvalidInputAndUnsupportedMethodsWithoutProxying() throws Exception {
        for (Object body : new Object[]{Map.of("days", 0), Map.of("days", 91), Map.of("note", "a".repeat(129))}) {
            mvc.perform(post("/api/admin/invites").cookie(admin).contentType("application/json").content(json.writeValueAsBytes(body)))
                    .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.detail").isArray());
        }
        mvc.perform(put("/api/admin/invites").cookie(admin)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/admin/invites/123").cookie(admin)).andExpect(status().isMethodNotAllowed());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM invites", Integer.class));
        assertEquals("active", create(Map.of("days", 1)).path("status").asText());
        assertEquals("active", create(Map.of("days", 90)).path("status").asText());
    }

    @Test
    void registersThroughAuthUsingJavaCreatedInvite() throws Exception {
        JsonNode invite = create(Map.of("note", "Новый слушатель"));
        mvc.perform(post("/api/auth/register").contentType("application/json").content(json.writeValueAsBytes(Map.of(
                "code", invite.path("code").asText().toLowerCase(java.util.Locale.ROOT), "username", "NewUser", "password", "secret1"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("NewUser"))
                .andExpect(header().exists("Set-Cookie"));
        verify(navidrome).createUser("NewUser", "secret1", "Новый слушатель");
        mvc.perform(get("/api/admin/invites").cookie(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("used")).andExpect(jsonPath("$[0].used_by").value("NewUser"));
        mvc.perform(delete("/api/admin/invites/" + invite.path("id").asLong()).cookie(admin)).andExpect(status().isConflict());
    }

    private JsonNode create(Object body) throws Exception {
        MvcResult result = mvc.perform(post("/api/admin/invites").cookie(admin).contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }
}
