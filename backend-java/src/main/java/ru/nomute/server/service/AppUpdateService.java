package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves Android app update manifests, APKs, and content-addressed bsdiff patches
 * directly from {@code <musicRoot>/.apk}, matching Python Hub's {@code app/api/system.py}.
 */
@Service
public class AppUpdateService {

    private static final Pattern ARTIFACT_PATTERN = Pattern.compile("^(apk|patch)-([0-9a-f]{64})\\.(apk|bsdiff)$");
    private static final Pattern LEGACY_APK_PATTERN = Pattern.compile("^(?:NoMute|HomeMusic)-\\d+\\.\\d+\\.\\d+-\\d+\\.apk$");
    private static final Pattern HEX64_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final String ARTIFACT_PREFIX = "/app/artifacts/";
    private static final MediaType APK_MEDIA_TYPE = MediaType.parseMediaType("application/vnd.android.package-archive");

    private final NoMuteProperties props;
    private final ObjectMapper mapper;

    public AppUpdateService(NoMuteProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public ObjectNode latestManifest() {
        ObjectNode data = readRelease();
        data.put("url", "/app/latest.apk");
        data.remove("file");

        JsonNode full = data.get("full");
        JsonNode dataSha = data.get("sha256");
        JsonNode dataSize = data.get("size");
        boolean fullValid = full != null
                && full.isObject()
                && validEntry(full, "apk")
                && dataSha != null && dataSha.isTextual() && dataSha.asText().equals(full.path("sha256").asText())
                && dataSize != null && dataSize.isIntegralNumber() && dataSize.asLong() == full.path("size").asLong();

        if (!fullValid) {
            data.remove("full");
            data.remove("patches");
            return data;
        }

        long fullSize = full.path("size").asLong();
        JsonNode versionNode = data.get("versionCode");
        boolean hasVersionCode = versionNode != null && versionNode.isIntegralNumber();
        long versionCode = hasVersionCode ? versionNode.asLong() : 0L;

        ArrayNode filteredPatches = mapper.createArrayNode();
        JsonNode patches = data.get("patches");
        if (patches != null && patches.isArray()) {
            for (JsonNode p : patches) {
                if (isValidPatch(p, hasVersionCode, versionCode, fullSize)) {
                    filteredPatches.add(p);
                }
            }
        }
        data.set("patches", filteredPatches);
        return data;
    }

    public ResponseEntity<Resource> latestApk() {
        ObjectNode data = readRelease();
        JsonNode fileNode = data.get("file");
        if (fileNode == null || !fileNode.isTextual() || !LEGACY_APK_PATTERN.matcher(fileNode.asText()).matches()) {
            throw notFound();
        }
        Path dir = apkDir();
        try {
            Path root = dir.toRealPath();
            Path candidate = dir.resolve(fileNode.asText());
            if (Files.isSymbolicLink(candidate) || !Files.isRegularFile(candidate)) {
                throw notFound();
            }
            Path resolved = candidate.toRealPath();
            if (!resolved.getParent().equals(root)) {
                throw notFound();
            }
            return ResponseEntity.ok()
                    .contentType(APK_MEDIA_TYPE)
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment().filename(resolved.getFileName().toString(), StandardCharsets.UTF_8).build().toString())
                    .body(new FileSystemResource(resolved));
        } catch (IOException ex) {
            throw notFound();
        }
    }

    public ResponseEntity<Resource> artifact(String name) {
        Path path = resolveArtifact(name, null, null, true);
        if (path == null) {
            throw notFound();
        }
        MediaType type = name.endsWith(".apk") ? APK_MEDIA_TYPE : MediaType.APPLICATION_OCTET_STREAM;
        return ResponseEntity.ok()
                .contentType(type)
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=" + TimeUnit.DAYS.toSeconds(365) + ", immutable")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
                .body(new FileSystemResource(path));
    }

    private boolean isValidPatch(JsonNode p, boolean hasVersionCode, long releaseVersionCode, long fullSize) {
        if (p == null || !p.isObject()) return false;
        if (!"bsdiff40-v1".equals(p.path("format").asText(null))) return false;
        JsonNode baseVc = p.get("baseVersionCode");
        if (baseVc == null || !baseVc.isIntegralNumber() || baseVc.asLong() <= 0) return false;
        if (!hasVersionCode || baseVc.asLong() >= releaseVersionCode) return false;
        JsonNode pSize = p.get("size");
        if (pSize == null || !pSize.isIntegralNumber() || pSize.asLong() >= fullSize) return false;
        JsonNode baseSha = p.get("baseSha256");
        if (baseSha == null || !baseSha.isTextual() || !HEX64_PATTERN.matcher(baseSha.asText()).matches()) return false;
        return validEntry(p, "patch");
    }

    private boolean validEntry(JsonNode entry, String kind) {
        if (entry == null || !entry.isObject()) return false;
        JsonNode urlNode = entry.get("url");
        JsonNode digestNode = entry.get("sha256");
        JsonNode sizeNode = entry.get("size");
        if (urlNode == null || !urlNode.isTextual()
                || digestNode == null || !digestNode.isTextual()
                || sizeNode == null || !sizeNode.isIntegralNumber()) {
            return false;
        }
        String url = urlNode.asText();
        long size = sizeNode.asLong();
        if (!url.startsWith(ARTIFACT_PREFIX) || size <= 0) return false;
        String name = url.substring(ARTIFACT_PREFIX.length());
        if (!name.startsWith(kind + "-")) return false;
        return resolveArtifact(name, size, digestNode.asText(), false) != null;
    }

    private Path resolveArtifact(String name, Long size, String digest, boolean verifySha256) {
        if (name == null) return null;
        Matcher m = ARTIFACT_PATTERN.matcher(name);
        if (!m.matches()) return null;
        String kind = m.group(1);
        String nameHash = m.group(2);
        String ext = m.group(3);
        if (!(("apk".equals(kind) && "apk".equals(ext)) || ("patch".equals(kind) && "bsdiff".equals(ext)))) {
            return null;
        }
        if (digest != null && !nameHash.equals(digest)) return null;

        Path artifactsDir = apkDir().resolve("artifacts");
        Path path = artifactsDir.resolve(name);
        try {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) return null;
            Path resolved = path.toRealPath();
            if (!resolved.getParent().equals(artifactsDir.toRealPath())) return null;
            if (size != null && (size <= 0 || Files.size(resolved) != size)) return null;
            if (verifySha256 && !sha256Hex(resolved).equals(nameHash)) return null;
            return resolved;
        } catch (IOException ex) {
            return null;
        }
    }

    private ObjectNode readRelease() {
        Path manifest = apkDir().resolve("latest.json");
        try {
            String raw = Files.readString(manifest, StandardCharsets.UTF_8);
            if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
            JsonNode parsed = mapper.readTree(raw);
            if (parsed == null || !parsed.isObject()) throw notFound();
            return (ObjectNode) parsed;
        } catch (IOException ex) {
            throw notFound();
        }
    }

    private Path apkDir() {
        return Path.of(props.musicRoot()).toAbsolutePath().normalize().resolve(".apk");
    }

    private static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            try (InputStream in = Files.newInputStream(file)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static HubApiException notFound() {
        return new HubApiException(HttpStatus.NOT_FOUND, "Нет сборки приложения");
    }
}
