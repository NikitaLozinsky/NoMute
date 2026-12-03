package ru.nomute.server;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AuthRoutingTests {
    @Autowired MockMvc mvc;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws Exception {
        String data = Files.createTempDirectory("nomute-auth-routing").toString();
        registry.add("nomute.data-dir", () -> data);
        registry.add("nomute.local-auth-enabled", () -> true);
        registry.add("nomute.hub-secret-key", AuthMigrationTests::key);
        registry.add("nomute.internal-secret", () -> "test-internal-key");
    }

    @Test
    void springSelectsLocalControllerAndRejectsAnonymousInternalRequests() throws Exception {
        mvc.perform(get("/api/auth/options")).andExpect(status().isOk()).andExpect(jsonPath("$.invites").value(true));
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType("application/json").content("{}"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/internal/session")).andExpect(status().isForbidden());
        mvc.perform(get("/internal/session").header("X-NoMute-Internal-Key", "test-internal-key")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/unknown")).andExpect(status().isNotFound());
    }
}
