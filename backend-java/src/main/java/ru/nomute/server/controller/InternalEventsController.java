package ru.nomute.server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.EventBusService;
import ru.nomute.server.service.FavoriteInputParser;
import ru.nomute.server.service.FavoriteInputParser.ValidationFailure;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Internal gateway endpoint accepting SSE notifications published by the Python Hub sidecar.
 */
@RestController
@RequestMapping("/internal/events")
public class InternalEventsController {

    private final HubSessionService sessions;
    private final EventBusService bus;
    private final ObjectMapper mapper;

    public InternalEventsController(HubSessionService sessions, EventBusService bus, ObjectMapper mapper) {
        this.sessions = sessions;
        this.bus = bus;
        this.mapper = mapper;
    }

    @PostMapping("/publish")
    public ResponseEntity<Map<String, Boolean>> publish(
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request
    ) {
        if (!sessions.acceptsInternalKey(request.getHeader(HubSessionService.INTERNAL_KEY_HEADER))) {
            throw new HubApiException(HttpStatus.FORBIDDEN, "Доступ запрещён");
        }
        JsonNode root = FavoriteInputParser.parseObject(mapper, rawBody);
        List<Map<String, Object>> errors = new ArrayList<>();

        long userId = 0L;
        JsonNode userIdNode = root.get("user_id");
        if (userIdNode == null || userIdNode.isNull()) {
            errors.add(FavoriteInputParser.error("missing", List.of("body", "user_id"), "Field required"));
        } else if (!userIdNode.isIntegralNumber()) {
            errors.add(FavoriteInputParser.error("int_parsing", List.of("body", "user_id"), "Input should be a valid integer"));
        } else {
            userId = userIdNode.asLong();
            if (userId < 1) {
                errors.add(FavoriteInputParser.error("greater_than_equal", List.of("body", "user_id"), "Input should be greater than or equal to 1"));
            }
        }

        String event = FavoriteInputParser.optionalString(root, "event", List.of("body", "event"), 1, 128, errors);
        if (event == null) {
            errors.add(FavoriteInputParser.error("missing", List.of("body", "event"), "Field required"));
        }

        JsonNode dataNode = root.get("data");
        Object data = Map.of();
        if (dataNode != null && !dataNode.isNull()) {
            if (!dataNode.isObject()) {
                errors.add(FavoriteInputParser.error("dict_type", List.of("body", "data"), "Input should be a valid dictionary"));
            } else {
                data = dataNode;
            }
        }

        if (!errors.isEmpty()) throw new ValidationFailure(errors);
        bus.publish(userId, event, data);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(Map.of("ok", true));
    }

    @ExceptionHandler(ValidationFailure.class)
    public ResponseEntity<Map<String, Object>> handleValidation(ValidationFailure ex) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", ex.detail));
    }
}
