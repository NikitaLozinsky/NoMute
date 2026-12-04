package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.EventBusService;
import ru.nomute.server.service.FavoriteInputParser;
import ru.nomute.server.service.FavoriteInputParser.ValidationFailure;
import ru.nomute.server.service.FavoriteService;
import ru.nomute.server.service.FavoriteService.StarCommandInput;
import ru.nomute.server.service.HubSessionService;

import java.util.Map;

/**
 * Handles {@code GET /api/starred} and {@code POST /api/star} directly in Java
 * with full schema and error parity against the Python Hub implementation.
 */
@RestController
@ConditionalOnProperty(prefix = "nomute", name = "local-favorites-enabled", havingValue = "true")
public class FavoriteController {

    private final HubSessionService sessions;
    private final FavoriteService favorites;
    private final EventBusService bus;
    private final ObjectMapper mapper;

    public FavoriteController(HubSessionService sessions, FavoriteService favorites, EventBusService bus, ObjectMapper mapper) {
        this.sessions = sessions;
        this.favorites = favorites;
        this.bus = bus;
        this.mapper = mapper;
    }

    @GetMapping("/api/starred")
    public ObjectNode starred(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        return favorites.starred(user);
    }

    @PostMapping("/api/star")
    public ObjectNode star(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        var user = sessions.requireUser(request);
        StarCommandInput input = FavoriteInputParser.parseStarInput(mapper, rawBody);
        ObjectNode result = favorites.star(user, input);
        bus.publish(user.id(), "library", Map.of("kind", input.unstar() ? "unstarred" : "starred"));
        return result;
    }

    @ExceptionHandler(ValidationFailure.class)
    public ResponseEntity<Map<String, Object>> handleValidation(ValidationFailure ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }
}
