package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.model.ServerModels.OsMusicFolder;
import ru.nomute.server.model.ServerModels.OsMusicImportResult;
import ru.nomute.server.model.ServerModels.OsMusicInfo;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Detects the host operating system's native Music directory (XDG ~/Music on Linux,
 * %USERPROFILE%\Music on Windows, ~/Music on macOS) and links/imports tracks into NoMute's library.
 */
@Service
public class OsMusicService {

    private static final Set<String> AUDIO_EXTS = Set.of(
            "mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav"
    );
    private static final Pattern XDG_LINE = Pattern.compile("^XDG_MUSIC_DIR=\"([^\"]+)\"");
    private static final String ROOT_BUCKET = "Корневая папка";

    private final NoMuteProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public OsMusicService(NoMuteProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public OsMusicInfo inspect() {
        String osName = System.getProperty("os.name", "Unknown");
        String osFamily = osFamily(osName);
        Path nativeDir = resolveNativeMusicDir(osFamily);
        Path targetRoot = targetPcMusicRoot();

        boolean exists = Files.isDirectory(nativeDir);
        if (!exists) {
            return new OsMusicInfo(osFamily, osName, nativeDir.toString(), false, 0, 0, 0, targetRoot.toString(), List.of());
        }

        Map<String, FolderAccumulator> buckets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int totalTracks = 0;
        long totalBytes = 0;
        int syncedTracks = 0;

        for (Path file : walkAudioFiles(nativeDir)) {
            Path rel = nativeDir.relativize(file);
            String folderName = rel.getNameCount() > 1 ? rel.getName(0).toString() : ROOT_BUCKET;
            long size = safeSize(file);
            boolean synced = Files.exists(targetRoot.resolve(rel));

            FolderAccumulator acc = buckets.computeIfAbsent(folderName, k -> new FolderAccumulator());
            acc.tracks++;
            acc.bytes += size;
            if (synced) {
                acc.synced++;
                syncedTracks++;
            }
            totalTracks++;
            totalBytes += size;
        }

        List<OsMusicFolder> folders = buckets.entrySet().stream()
                .map(e -> new OsMusicFolder(
                        e.getKey(),
                        e.getValue().tracks,
                        Math.max(1, e.getValue().bytes / (1024 * 1024)),
                        e.getValue().synced
                ))
                .sorted(Comparator.comparingInt(OsMusicFolder::track_count).reversed().thenComparing(OsMusicFolder::name))
                .toList();

        return new OsMusicInfo(
                osFamily,
                osName,
                nativeDir.toString(),
                true,
                totalTracks,
                totalBytes == 0 ? 0 : Math.max(1, totalBytes / (1024 * 1024)),
                syncedTracks,
                targetRoot.toString(),
                folders
        );
    }

    public OsMusicImportResult importNativeMusic(List<String> requestedFolders, HttpServletRequest request) {
        requireAdminSession(request);

        String osFamily = osFamily(System.getProperty("os.name", "Unknown"));
        Path nativeDir = resolveNativeMusicDir(osFamily);
        if (!Files.isDirectory(nativeDir)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Нативная папка музыки не найдена: " + nativeDir);
        }
        Path targetRoot = targetPcMusicRoot();

        Set<String> filter = new HashSet<>();
        if (requestedFolders != null) {
            for (String f : requestedFolders) {
                if (f != null && !f.isBlank() && !f.contains("..") && !f.contains("/") && !f.contains("\\")) {
                    filter.add(f.trim());
                }
            }
        }

        int imported = 0;
        int skipped = 0;
        for (Path src : walkAudioFiles(nativeDir)) {
            Path rel = nativeDir.relativize(src);
            String bucket = rel.getNameCount() > 1 ? rel.getName(0).toString() : ROOT_BUCKET;
            if (!filter.isEmpty() && !filter.contains(bucket)) {
                continue;
            }
            Path dst = targetRoot.resolve(rel).normalize();
            if (!dst.startsWith(targetRoot)) continue;
            if (Files.exists(dst)) {
                skipped++;
                continue;
            }
            try {
                Files.createDirectories(dst.getParent());
                try {
                    Files.createLink(dst, src);
                } catch (IOException | UnsupportedOperationException ex) {
                    Files.copy(src, dst);
                }
                imported++;
            } catch (IOException ignored) {
                /* skip unreadable file without failing whole import */
            }
        }

        boolean scanTriggered = imported > 0 && triggerHubRescan(request);
        return new OsMusicImportResult(imported, skipped, scanTriggered, targetRoot.toString());
    }

    private Path targetPcMusicRoot() {
        return Path.of(props.musicRoot()).toAbsolutePath().normalize().resolve("library").resolve("PC-Music");
    }

    static String osFamily(String osName) {
        String lower = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (lower.contains("win")) return "windows";
        if (lower.contains("mac") || lower.contains("darwin")) return "macos";
        if (lower.contains("linux")) return "linux";
        return "other";
    }

    Path resolveNativeMusicDir(String osFamily) {
        String home = System.getProperty("user.home", "/tmp");
        if ("linux".equals(osFamily)) {
            String xdgEnv = System.getenv("XDG_MUSIC_DIR");
            if (xdgEnv != null && !xdgEnv.isBlank()) {
                Path p = Path.of(xdgEnv.trim());
                if (Files.isDirectory(p)) return p;
            }
            Path userDirs = Path.of(home, ".config", "user-dirs.dirs");
            if (Files.isRegularFile(userDirs)) {
                try {
                    for (String line : Files.readAllLines(userDirs)) {
                        Matcher m = XDG_LINE.matcher(line.trim());
                        if (m.matches()) {
                            String raw = m.group(1).replace("$HOME", home);
                            Path p = Path.of(raw).normalize();
                            if (Files.isDirectory(p)) return p;
                        }
                    }
                } catch (IOException ignored) {
                    /* fall through to defaults */
                }
            }
            for (String candidate : List.of("Music", "Музыка")) {
                Path p = Path.of(home, candidate);
                if (Files.isDirectory(p)) return p;
            }
            return Path.of(home, "Music");
        }
        return Path.of(home, "Music");
    }

    private List<Path> walkAudioFiles(Path root) {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(root, 6)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                Path rel = root.relativize(p);
                for (Path part : rel) {
                    if (part.toString().startsWith(".")) return;
                }
                if (isAudioFile(p.getFileName().toString())) {
                    out.add(p);
                }
            });
        } catch (IOException ignored) {
            /* best effort */
        }
        return out;
    }

    private static boolean isAudioFile(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) return false;
        return AUDIO_EXTS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static long safeSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private void requireAdminSession(HttpServletRequest req) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(trimSlash(props.pythonHubUrl()) + "/api/auth/me"))
                .timeout(Duration.ofSeconds(4))
                .GET();
        copyAuthHeaders(req, b);
        try {
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 401) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Требуется вход");
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Не удалось проверить права администратора");
            }
            JsonNode root = mapper.readTree(res.body());
            if (!root.path("is_admin").asBoolean(false)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Подключение папки ПК доступно только администратору");
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Python Sidecar недоступен");
        }
    }

    private boolean triggerHubRescan(HttpServletRequest req) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(trimSlash(props.pythonHubUrl()) + "/api/library/rescan"))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.noBody());
        copyAuthHeaders(req, b);
        try {
            HttpResponse<Void> res = http.send(b.build(), HttpResponse.BodyHandlers.discarding());
            return res.statusCode() >= 200 && res.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }

    private static void copyAuthHeaders(HttpServletRequest req, HttpRequest.Builder builder) {
        String cookie = req.getHeader("Cookie");
        if (cookie != null && !cookie.isBlank()) builder.header("Cookie", cookie);
        String auth = req.getHeader("Authorization");
        if (auth != null && !auth.isBlank()) builder.header("Authorization", auth);
    }

    private static String trimSlash(String value) {
        return value == null ? "" : value.trim().replaceAll("/+$", "");
    }

    private static final class FolderAccumulator {
        int tracks;
        long bytes;
        int synced;
    }
}
