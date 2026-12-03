package ru.nomute.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AppUpdateControllerTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static Path musicRoot;
    private static Path apkDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        musicRoot = Files.createTempDirectory("nomute-apk-test");
        apkDir = musicRoot.resolve(".apk");
        r.add("nomute.music-root", () -> musicRoot.toString());
        r.add("nomute.data-dir", () -> musicRoot.resolve("java-data").toString());
    }

    @Autowired MockMvc mvc;

    @BeforeEach
    void resetDir() throws Exception {
        if (Files.exists(apkDir)) {
            try (var stream = Files.walk(apkDir)) {
                stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
        Files.createDirectories(apkDir);
    }

    @Test
    void historicalManifestWithBomAndLegacyDownload() throws Exception {
        Files.write(apkDir.resolve("NoMute-1.0.0-2.apk"), "old".getBytes(StandardCharsets.UTF_8));
        String json = "\uFEFF" + JSON.writeValueAsString(Map.of("file", "NoMute-1.0.0-2.apk", "versionCode", 2));
        Files.writeString(apkDir.resolve("latest.json"), json, StandardCharsets.UTF_8);

        mvc.perform(get("/app/latest.json"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"url\":\"/app/latest.apk\",\"versionCode\":2}", true));

        mvc.perform(get("/app/latest.apk"))
                .andExpect(status().isOk())
                .andExpect(content().bytes("old".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void immutableArtifactsAndInvalidPatchesAreFiltered() throws Exception {
        Path artifacts = Files.createDirectories(apkDir.resolve("artifacts"));
        byte[] apk = "new apk".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(apk);
        String name = "apk-" + digest + ".apk";
        Files.write(artifacts.resolve(name), apk);
        Map<String, Object> full = Map.of("url", "/app/artifacts/" + name, "size", apk.length, "sha256", digest);

        byte[] patchBytes = "delta".getBytes(StandardCharsets.UTF_8);
        String patchHash = sha256(patchBytes);
        String patchName = "patch-" + patchHash + ".bsdiff";
        Files.write(artifacts.resolve(patchName), patchBytes);
        Map<String, Object> patch = Map.of(
                "url", "/app/artifacts/" + patchName,
                "size", patchBytes.length,
                "sha256", patchHash,
                "baseVersionCode", 2,
                "baseSha256", "a".repeat(64),
                "format", "bsdiff40-v1"
        );

        Map<String, Object> manifest = Map.of(
                "file", "NoMute-1.0.1-3.apk",
                "versionCode", 3,
                "size", apk.length,
                "sha256", digest,
                "full", full,
                "patches", List.of(patch, Map.of("url", "/app/artifacts/../../secret"))
        );
        Files.writeString(apkDir.resolve("latest.json"), JSON.writeValueAsString(manifest));

        String res = mvc.perform(get("/app/latest.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode data = JSON.readTree(res);
        assertEquals(JSON.valueToTree(full), data.path("full"));
        assertEquals(JSON.valueToTree(List.of(patch)), data.path("patches"));

        mvc.perform(get((String) full.get("url")))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("immutable")))
                .andExpect(content().bytes(apk));

        Files.writeString(artifacts.resolve(name), "corrupt");
        mvc.perform(get((String) full.get("url"))).andExpect(status().isNotFound());

        Files.writeString(artifacts.resolve(name), "short");
        String afterShort = mvc.perform(get("/app/latest.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertFalse(JSON.readTree(afterShort).has("full"));
    }

    @Test
    void invalidOrOversizedPatchesAreDroppedWhileFullStaysOffered() throws Exception {
        List<Map<String, Object>> badOverrides = List.of(
                Map.of("baseVersionCode", 3),
                Map.of("baseVersionCode", 0),
                Map.of("baseSha256", "A".repeat(64)),
                Map.of("baseSha256", "abc"),
                Map.of("format", "bsdiff40-v2"),
                Map.of("size", 4)
        );
        for (Map<String, Object> override : badOverrides) {
            resetDir();
            publish("new apk".getBytes(StandardCharsets.UTF_8), "delta".getBytes(StandardCharsets.UTF_8), override, Map.of());
            JsonNode data = JSON.readTree(mvc.perform(get("/app/latest.json")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            assertTrue(data.path("patches").isArray() && data.path("patches").isEmpty(), override.toString());
            assertTrue(data.has("full"), override.toString());
        }

        // Patch not smaller than APK is dropped.
        resetDir();
        publish("tiny".getBytes(StandardCharsets.UTF_8), "not smaller!".getBytes(StandardCharsets.UTF_8), Map.of(), Map.of());
        JsonNode oversize = JSON.readTree(mvc.perform(get("/app/latest.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertTrue(oversize.path("patches").isEmpty());
    }

    @Test
    void fullDisagreementHidesNewMetadataAndLegacyFieldsStayIntact() throws Exception {
        publish("new apk".getBytes(StandardCharsets.UTF_8), "delta".getBytes(StandardCharsets.UTF_8),
                Map.of(), Map.of("sha256", "b".repeat(64)));
        JsonNode mismatch = JSON.readTree(mvc.perform(get("/app/latest.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertFalse(mismatch.has("full"));
        assertFalse(mismatch.has("patches"));
        assertEquals("/app/latest.apk", mismatch.path("url").asText());
        assertEquals(3, mismatch.path("versionCode").asInt());
        mvc.perform(get("/app/latest.apk")).andExpect(status().isOk())
                .andExpect(content().bytes("new apk".getBytes(StandardCharsets.UTF_8)));

        resetDir();
        publish("new apk".getBytes(StandardCharsets.UTF_8), "delta".getBytes(StandardCharsets.UTF_8), Map.of(), Map.of());
        JsonNode ok = JSON.readTree(mvc.perform(get("/app/latest.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertEquals("/app/latest.apk", ok.path("url").asText());
        assertFalse(ok.has("file"));
        assertEquals("1.0.1", ok.path("versionName").asText());
    }

    @Test
    void artifactSecurityAndMissingOrBrokenManifestAndTraversalReturn404() throws Exception {
        Files.writeString(apkDir.resolve("latest.json"), "{}");
        for (String name : List.of(
                "apk-" + "a".repeat(64) + ".bsdiff",
                "patch-" + "a".repeat(64) + ".apk",
                "apk-" + "A".repeat(64) + ".apk",
                "apk-" + "a".repeat(63) + ".apk",
                "latest.json"
        )) {
            mvc.perform(get("/app/artifacts/" + name)).andExpect(status().isNotFound());
        }

        Path artifacts = Files.createDirectories(apkDir.resolve("artifacts"));
        String digest = sha256("expected".getBytes(StandardCharsets.UTF_8));
        Files.writeString(artifacts.resolve("patch-" + digest + ".bsdiff"), "other bytes");
        mvc.perform(get("/app/artifacts/patch-" + digest + ".bsdiff")).andExpect(status().isNotFound());

        for (String content : new String[]{null, "not json", "[]"}) {
            Files.deleteIfExists(apkDir.resolve("latest.json"));
            if (content != null) Files.writeString(apkDir.resolve("latest.json"), content);
            mvc.perform(get("/app/latest.json")).andExpect(status().isNotFound());
            mvc.perform(get("/app/latest.apk")).andExpect(status().isNotFound());
        }

        Files.writeString(musicRoot.resolve("secret.apk"), "secret");
        Files.writeString(apkDir.resolve("latest.json"), "{\"file\":\"../secret.apk\",\"versionCode\":1}");
        mvc.perform(get("/app/latest.apk")).andExpect(status().isNotFound());
    }

    private void publish(byte[] apk, byte[] patchBytes, Map<String, Object> patchOver, Map<String, Object> manifestOver) throws Exception {
        Path artifacts = Files.createDirectories(apkDir.resolve("artifacts"));
        String digest = sha256(apk);
        Files.write(artifacts.resolve("apk-" + digest + ".apk"), apk);
        Map<String, Object> full = Map.of("url", "/app/artifacts/apk-" + digest + ".apk", "size", apk.length, "sha256", digest);
        String patchHash = sha256(patchBytes);
        Files.write(artifacts.resolve("patch-" + patchHash + ".bsdiff"), patchBytes);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("url", "/app/artifacts/patch-" + patchHash + ".bsdiff");
        patch.put("size", patchBytes.length);
        patch.put("sha256", patchHash);
        patch.put("baseVersionCode", 2);
        patch.put("baseSha256", "a".repeat(64));
        patch.put("format", "bsdiff40-v1");
        patch.putAll(patchOver);

        Files.write(apkDir.resolve("NoMute-1.0.1-3.apk"), apk);
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("file", "NoMute-1.0.1-3.apk");
        manifest.put("versionCode", 3);
        manifest.put("versionName", "1.0.1");
        manifest.put("size", apk.length);
        manifest.put("sha256", digest);
        manifest.put("full", full);
        manifest.put("patches", List.of(patch));
        manifest.putAll(manifestOver);
        Files.writeString(apkDir.resolve("latest.json"), JSON.writeValueAsString(manifest));
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
