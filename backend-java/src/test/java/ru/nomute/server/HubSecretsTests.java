package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import ru.nomute.server.security.HubSecrets;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class HubSecretsTests {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static String key() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        return Base64.getUrlEncoder().encodeToString(bytes);
    }

    static JsonNode fixture(String name) throws Exception {
        try (var in = HubSecretsTests.class.getResourceAsStream("/medialib/" + name + ".json")) {
            assertNotNull(in);
            return JSON.readTree(in);
        }
    }

    @Test
    void existingHubCredentialsRemainReadableWithoutTtlOrReEncryption() throws Exception {
        var secrets = new HubSecrets(key());
        for (JsonNode vector : fixture("secrets")) {
            String plain = vector.path("plain").asText();
            assertEquals(plain, secrets.decrypt(vector.path("encrypted").asText()));
            assertEquals(plain, secrets.decrypt(secrets.encrypt(plain)));
            assertNotEquals(secrets.encrypt(plain), secrets.encrypt(plain));
        }
    }

    @Test
    void fernetAuthenticatesEveryByteAndRejectsInvalidKeyWithoutLeakingInput() throws Exception {
        var secrets = new HubSecrets(key());
        String token = fixture("secrets").path(0).path("encrypted").asText();
        byte[] bytes = Base64.getUrlDecoder().decode(token);
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] ^= 1;
            String altered = Base64.getUrlEncoder().encodeToString(bytes);
            var ex = assertThrows(IllegalStateException.class, () -> secrets.decrypt(altered));
            assertFalse(ex.getMessage().contains(altered));
            bytes[i] ^= 1;
        }
        String wrong = Base64.getUrlEncoder().encodeToString(new byte[32]);
        assertThrows(IllegalStateException.class, () -> new HubSecrets(wrong).decrypt(token));
        for (String invalid : List.of("", "not-base64", Base64.getUrlEncoder().encodeToString(new byte[31]))) {
            assertThrows(IllegalArgumentException.class, () -> new HubSecrets(invalid));
            assertThrows(IllegalStateException.class, () -> secrets.decrypt(invalid));
        }
        assertThrows(IllegalStateException.class, () -> secrets.decrypt(null));
    }

    @Test
    void cookieIdentifiersMatchHubAndNewTokensHave256Bits() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", HubSecrets.hashToken(""));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", HubSecrets.hashToken("abc"));
        assertEquals(HubSecrets.hashToken("abc"), HubSecrets.hashToken("aбb😀c"));
        var tokens = new HashSet<String>();
        for (int i = 0; i < 1000; i++) {
            String token = HubSecrets.newSessionToken();
            assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
            assertEquals(32, Base64.getUrlDecoder().decode(token).length);
            assertTrue(tokens.add(token));
        }
    }
}
