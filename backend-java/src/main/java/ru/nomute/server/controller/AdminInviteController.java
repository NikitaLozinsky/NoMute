package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import ru.nomute.server.service.AccountStoreService;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/invites")
@ConditionalOnProperty(prefix = "nomute", name = "local-auth-enabled", havingValue = "true")
public class AdminInviteController {
    public static class InviteIn {
        @NotNull @Size(max = 128) public String note = "";
        @Min(1) @Max(90) public Integer days;
    }

    private final AccountStoreService accounts;
    private final HubSessionService sessions;

    public AdminInviteController(AccountStoreService accounts, HubSessionService sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    @ModelAttribute
    public void requireAdmin(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var user = sessions.requireUser(request);
        if (!user.isAdmin()) throw new HubApiException(HttpStatus.FORBIDDEN, "Только для администратора");
        request.setAttribute("inviteAdminId", user.id());
    }

    @GetMapping
    public List<AccountStoreService.InviteOut> list() { return accounts.listInvites(); }

    @PostMapping
    public AccountStoreService.InviteOut create(@Valid @RequestBody InviteIn body, HttpServletRequest request) {
        return accounts.createInvite((long) request.getAttribute("inviteAdminId"), body.note, body.days);
    }

    @DeleteMapping("/{inviteId}")
    public Map<String, Boolean> delete(@PathVariable long inviteId) {
        accounts.deleteInvite(inviteId);
        return Map.of("ok", true);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<?> invalidBody(MethodArgumentNotValidException ex) {
        var errors = ex.getBindingResult().getFieldErrors().stream().map(e -> Map.of(
                "loc", List.of("body", e.getField()), "msg", e.getDefaultMessage(), "type", "value_error")).toList();
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", errors));
    }
}
