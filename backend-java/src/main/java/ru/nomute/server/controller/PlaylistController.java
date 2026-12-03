package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.ResponseEntity;
import ru.nomute.server.service.HubSessionService;
import java.util.Map;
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
    @PostMapping
    public ObjectNode create(@RequestBody(required = false) byte[] body, HttpServletRequest request) {
        return library.createPlaylist(request, body);
    }

    @PostMapping("/{id}/add")
    public Map<String, Object> add(@PathVariable String id, @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        return library.addPlaylistTracks(request, id, body);
    }

    @PostMapping("/{id}/remove")
    public Map<String, Boolean> remove(@PathVariable String id, @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        return library.removePlaylistTracks(request, id, body);
    }

    @DeleteMapping("/{id}")
    public Map<String, Boolean> delete(@PathVariable String id, HttpServletRequest request) {
        return library.deletePlaylist(request, id);
    }

    @ExceptionHandler(HubSessionService.InvalidPlaylistInput.class)
    public ResponseEntity<?> invalid(HubSessionService.InvalidPlaylistInput ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }
}
