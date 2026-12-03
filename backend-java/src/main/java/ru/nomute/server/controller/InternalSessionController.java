package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;

import java.util.Map;

@RestController
public class InternalSessionController {
    private final HubSessionService sessions;

    public InternalSessionController(HubSessionService sessions) { this.sessions = sessions; }

    @GetMapping("/internal/session")
    public ResponseEntity<?> session(HttpServletRequest request) {
        if (!sessions.acceptsInternalKey(request.getHeader(HubSessionService.INTERNAL_KEY_HEADER))) {
            throw new HubApiException(HttpStatus.FORBIDDEN, "Доступ запрещён");
        }
        var user = sessions.requireUser(request);
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(Map.of(
                "id", user.id(), "username", user.username(), "password", user.password(), "is_admin", user.isAdmin()));
    }
}
