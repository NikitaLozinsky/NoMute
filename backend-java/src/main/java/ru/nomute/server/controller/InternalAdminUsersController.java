package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.nomute.server.service.AccountStoreService;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;

/**
 * Internal gateway endpoint serving admin user metadata owned by the Java account store.
 */
@RestController
@RequestMapping("/internal/admin/users")
public class InternalAdminUsersController {

    private final AccountStoreService accounts;
    private final HubSessionService sessions;

    public InternalAdminUsersController(AccountStoreService accounts, HubSessionService sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    @GetMapping
    public ResponseEntity<?> listUsers(HttpServletRequest request) {
        requireInternalKey(request);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(accounts.listAdminUsers());
    }

    @GetMapping("/{userId}")
    public ResponseEntity<?> getUser(@PathVariable long userId, HttpServletRequest request) {
        requireInternalKey(request);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(accounts.findAdminUser(userId));
    }

    private void requireInternalKey(HttpServletRequest request) {
        if (!sessions.acceptsInternalKey(request.getHeader(HubSessionService.INTERNAL_KEY_HEADER))) {
            throw new HubApiException(HttpStatus.FORBIDDEN, "Доступ запрещён");
        }
    }
}
