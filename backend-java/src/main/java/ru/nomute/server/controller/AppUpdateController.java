package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.AppUpdateService;

/**
 * Serves Android application release manifests and binaries directly from Java.
 */
@RestController
public class AppUpdateController {

    private final AppUpdateService updates;

    public AppUpdateController(AppUpdateService updates) {
        this.updates = updates;
    }

    @GetMapping("/app/latest.json")
    public ObjectNode latestJson() {
        return updates.latestManifest();
    }

    @GetMapping("/app/latest.apk")
    public ResponseEntity<Resource> latestApk() {
        return updates.latestApk();
    }

    @GetMapping("/app/artifacts/{name}")
    public ResponseEntity<Resource> artifact(@PathVariable String name) {
        return updates.artifact(name);
    }
}
