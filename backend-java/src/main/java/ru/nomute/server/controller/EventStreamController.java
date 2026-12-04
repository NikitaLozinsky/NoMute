package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import ru.nomute.server.service.EventBusService;
import ru.nomute.server.service.HubSessionService;

/**
 * Serves {@code GET /api/events} directly as a Java SSE stream when local events are enabled.
 */
@RestController
@ConditionalOnProperty(prefix = "nomute", name = "local-events-enabled", havingValue = "true")
public class EventStreamController {

    private final HubSessionService sessions;
    private final EventBusService bus;

    public EventStreamController(HubSessionService sessions, EventBusService bus) {
        this.sessions = sessions;
        this.bus = bus;
    }

    @GetMapping(path = "/api/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(HttpServletRequest request, HttpServletResponse response) {
        var user = sessions.requireUser(request);
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        return bus.subscribe(user.id());
    }
}
