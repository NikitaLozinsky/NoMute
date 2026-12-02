package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.MediaLibraryService;

@RestController
@RequestMapping("/api/playlists")
public class PlaylistController {
    private final MediaLibraryService library;

    public PlaylistController(MediaLibraryService library) { this.library = library; }

    @GetMapping
    public ArrayNode playlists(HttpServletRequest request) { return library.playlists(request); }

    @GetMapping("/{id}")
    public ObjectNode playlist(@PathVariable String id, HttpServletRequest request) {
        return library.playlist(request, id);
    }
}
