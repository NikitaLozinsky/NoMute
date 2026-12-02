package ru.nomute.server.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * DTO records shared across NoMute Java API controllers.
 */
public final class ServerModels {

    private ServerModels() {}

    public record HealthResponse(
            boolean ok,
            String engine,
            String java_version,
            boolean navidrome,
            boolean python_hub,
            String web_build,
            List<String> capabilities
    ) {}

    public record EndpointItem(
            String kind,
            String label,
            String web_url,
            String music_url,
            String apk_url,
            String hint
    ) {}

    public record AndroidConnectInfo(
            String music_server_url,
            String hub_server_url,
            String apk_url,
            List<String> steps
    ) {}

    public record ServerConnectInfo(
            String node_name,
            String engine,
            String java_version,
            String recommended_web_url,
            String recommended_music_url,
            String apk_url,
            List<String> lan_ips,
            List<EndpointItem> endpoints,
            AndroidConnectInfo android,
            boolean python_sidecar_up,
            boolean navidrome_up
    ) {}

    public record ShowcaseItem(
            long id,
            String title,
            String subtitle,
            String badge,
            String icon,
            String target_path,
            boolean pinned,
            String created_at
    ) {}

    public record ShowcaseResponse(
            String node_name,
            String welcome_title,
            String welcome_subtitle,
            List<ShowcaseItem> items,
            List<String> quick_queries
    ) {}

    public record CreateShowcaseRequest(
            @NotBlank @Size(max = 80) String title,
            @NotBlank @Size(max = 180) String subtitle,
            @Size(max = 32) String badge,
            @Size(max = 24) String icon,
            @NotBlank @Size(max = 180) String target_path
    ) {}

    public record OsMusicFolder(
            String name,
            int track_count,
            long size_mb,
            int synced_count
    ) {}

    public record OsMusicInfo(
            String os_family,
            String os_name,
            String detected_path,
            boolean exists,
            int total_tracks,
            long total_mb,
            int synced_tracks,
            String target_path,
            List<OsMusicFolder> folders
    ) {}

    public record OsMusicImportRequest(
            List<String> folders
    ) {}

    public record OsMusicImportResult(
            int imported_count,
            int skipped_existing,
            boolean scan_triggered,
            String target_path
    ) {}

    public record RemoteDownloadRequest(
            @NotBlank String target_url,
            String username,
            String password,
            @jakarta.validation.constraints.NotNull com.fasterxml.jackson.databind.JsonNode body
    ) {}

    public record NdArtistOut(
            String id,
            String name,
            int album_count,
            String cover_url,
            boolean starred
    ) {}
}
