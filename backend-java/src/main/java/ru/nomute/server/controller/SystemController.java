package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.nomute.server.model.ServerModels.CreateShowcaseRequest;
import ru.nomute.server.model.ServerModels.HealthResponse;
import ru.nomute.server.model.ServerModels.OsMusicImportRequest;
import ru.nomute.server.model.ServerModels.OsMusicImportResult;
import ru.nomute.server.model.ServerModels.OsMusicInfo;
import ru.nomute.server.model.ServerModels.RemoteDownloadRequest;
import ru.nomute.server.model.ServerModels.ServerConnectInfo;
import ru.nomute.server.model.ServerModels.ShowcaseItem;
import ru.nomute.server.model.ServerModels.ShowcaseResponse;
import ru.nomute.server.service.NetworkDiscoveryService;
import ru.nomute.server.service.OsMusicService;
import ru.nomute.server.service.RemoteRelayService;
import ru.nomute.server.service.ShowcaseService;

import java.util.List;
import java.util.Map;

/**
 * Core Java endpoints: server health, LAN/VPS endpoint discovery for sharing, and Server Showcase.
 */
@RestController
public class SystemController {

    private final NetworkDiscoveryService network;
    private final ShowcaseService showcase;
    private final OsMusicService osMusic;
    private final RemoteRelayService relay;

    public SystemController(NetworkDiscoveryService network, ShowcaseService showcase, OsMusicService osMusic, RemoteRelayService relay) {
        this.network = network;
        this.showcase = showcase;
        this.osMusic = osMusic;
        this.relay = relay;
    }

    @GetMapping("/healthz")
    public HealthResponse healthz() {
        return new HealthResponse(
                true,
                "java",
                System.getProperty("java.version"),
                network.probeNavidrome(),
                network.probePythonSidecar(),
                network.readWebBuild(),
                List.of(
                        "java_core_v1",
                        "lan_discovery_v1",
                        "server_showcase_v1",
                        "typed_favorites_v1",
                        "smart_shuffle_v1"
                )
        );
    }

    @GetMapping("/api/server/connect")
    public ServerConnectInfo connectInfo(HttpServletRequest request) {
        return network.buildConnectInfo(request);
    }

    @GetMapping("/api/server/local-music")
    public OsMusicInfo localMusicInfo() {
        return osMusic.inspect();
    }

    @PostMapping("/api/server/local-music/import")
    public OsMusicImportResult importLocalMusic(
            @RequestBody(required = false) OsMusicImportRequest body,
            HttpServletRequest request
    ) {
        return osMusic.importNativeMusic(body == null ? null : body.folders(), request);
    }

    @PostMapping("/api/server/remote-download")
    public com.fasterxml.jackson.databind.JsonNode remoteDownload(
            @Valid @RequestBody RemoteDownloadRequest body,
            HttpServletRequest request
    ) {
        return relay.relayDownload(body, request);
    }

    @GetMapping("/api/showcase")
    public ShowcaseResponse getShowcase() {
        return showcase.getShowcase();
    }

    @PostMapping("/api/showcase/items")
    public ShowcaseItem createShowcaseItem(@Valid @RequestBody CreateShowcaseRequest request) {
        return showcase.createItem(request);
    }

    @DeleteMapping("/api/showcase/items/{id}")
    public Map<String, Boolean> deleteShowcaseItem(@PathVariable long id) {
        if (!showcase.deleteItem(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Элемент витрины не найден");
        }
        return Map.of("ok", true);
    }
}
