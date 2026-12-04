package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.EventBusService;
import ru.nomute.server.service.FavoriteInputParser;
import ru.nomute.server.service.FavoriteInputParser.ValidationFailure;
import ru.nomute.server.service.HubSessionService;
import ru.nomute.server.service.SearchHistoryStoreService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Handles {@code GET/POST/DELETE /api/search/history} directly in Java
 * when {@code nomute.local-search-history-enabled=true}.
 */
@RestController
@RequestMapping("/api/search/history")
@ConditionalOnProperty(prefix = "nomute", name = "local-search-history-enabled", havingValue = "true")
public class SearchHistoryController {

    private final HubSessionService sessions;
    private final SearchHistoryStoreService store;
    private final EventBusService bus;
    private final ObjectMapper mapper;

    public SearchHistoryController(
            HubSessionService sessions,
            SearchHistoryStoreService store,
            EventBusService bus,
            ObjectMapper mapper
    ) {
        this.sessions = sessions;
        this.store = store;
        this.bus = bus;
        this.mapper = mapper;
    }

    @GetMapping
    public ResponseEntity<Map<String, List<String>>> get(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(Map.of("queries", store.recentQueries(user.id())));
    }

    @PostMapping
    public Map<String, Boolean> remember(@RequestBody(required = false) byte[] rawBody, HttpServletRequest request) {
        var user = sessions.requireUser(request);
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();
        String query = parseQuery(root, errors);
        if (!errors.isEmpty()) throw new ValidationFailure(errors);

        store.remember(user.id(), query);
        bus.publish(user.id(), "search_history", Map.of());
        return Map.of("ok", true);
    }

    @DeleteMapping
    public Map<String, Boolean> clear(HttpServletRequest request) {
        var user = sessions.requireUser(request);
        store.clear(user.id());
        bus.publish(user.id(), "search_history", Map.of());
        return Map.of("ok", true);
    }

    @ExceptionHandler(ValidationFailure.class)
    public ResponseEntity<Map<String, Object>> handleValidation(ValidationFailure ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }

    private static String parseQuery(JsonNode root, List<Map<String, Object>> errors) {
        JsonNode node = root.get("query");
        if (node == null) {
            errors.add(FavoriteInputParser.error("missing", List.of("body", "query"), "Field required"));
            return null;
        }
        if (!node.isTextual()) {
            errors.add(FavoriteInputParser.error("string_type", List.of("body", "query"), "Input should be a valid string"));
            return null;
        }
        String stripped = node.asText().strip();
        if (stripped.length() < 2) {
            errors.add(FavoriteInputParser.error("string_too_short", List.of("body", "query"), "String should have at least 2 characters"));
            return null;
        }
        if (stripped.length() > 512) {
            errors.add(FavoriteInputParser.error("string_too_long", List.of("body", "query"), "String should have at most 512 characters"));
            return null;
        }
        return stripped;
    }
}
