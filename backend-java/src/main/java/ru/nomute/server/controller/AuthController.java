package ru.nomute.server.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import ru.nomute.server.config.NoMuteProperties;
import ru.nomute.server.service.AccountStoreService;
import ru.nomute.server.service.AuthService;
import ru.nomute.server.service.HubApiException;
import ru.nomute.server.service.HubSessionService;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@ConditionalOnProperty(prefix = "nomute", name = "local-auth-enabled", havingValue = "true")
public class AuthController {
    public record LoginIn(@NotNull String username, @NotNull String password) {}
    public record RegisterIn(@NotNull String code, @NotNull String username, @NotNull String password) {}
    public record EmailCodeIn(@NotNull @Size(max = 320) String email) {}
    public record EmailRegisterIn(@NotNull @Size(max = 320) String email, @NotNull @Size(max = 16) String code,
                                  @NotNull String username, @NotNull String password) {}
    public record GoogleIn(@NotNull String id_token, String code, String username) {}
    public record GoogleLinkIn(@NotNull String id_token) {}
    private final AuthService auth;
    private final AccountStoreService store;
    private final NoMuteProperties props;

    public AuthController(AuthService auth, AccountStoreService store, NoMuteProperties props) {
        this.auth = auth;
        this.store = store;
        this.props = props;
    }

    @ModelAttribute
    public void noStore(HttpServletResponse response) { response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store"); }

    @GetMapping("/options")
    public Map<String, Object> options() { return auth.options(); }

    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody LoginIn body, HttpServletRequest request, HttpServletResponse response) {
        try { return signedIn(auth.passwordLogin(body.username(), body.password()), request, response, false); }
        catch (HubApiException ex) {
            if (ex.status().value() == 429) response.setHeader(HttpHeaders.RETRY_AFTER, "30");
            throw ex;
        }
    }

    @PostMapping("/register")
    public Map<String, Object> register(@Valid @RequestBody RegisterIn body, HttpServletRequest request, HttpServletResponse response) {
        return signedIn(auth.register(body.code(), body.username(), body.password()), request, response, false);
    }

    @PostMapping("/email/code")
    public Map<String, Integer> emailCode(@Valid @RequestBody EmailCodeIn body) { return Map.of("resend_in", auth.sendEmailCode(body.email())); }

    @PostMapping("/email/register")
    public Map<String, Object> emailRegister(@Valid @RequestBody EmailRegisterIn body, HttpServletRequest request, HttpServletResponse response) {
        return signedIn(auth.registerByEmail(body.email(), body.code(), body.username(), body.password()), request, response, false);
    }

    @PostMapping("/google")
    public Map<String, Object> google(@Valid @RequestBody GoogleIn body, HttpServletRequest request, HttpServletResponse response) {
        return signedIn(auth.googleLogin(body.id_token(), body.code(), body.username()), request, response, true);
    }

    @PostMapping("/google/link")
    public Map<String, Object> linkGoogle(@Valid @RequestBody GoogleLinkIn body, HttpServletRequest request) {
        return auth.me(auth.linkGoogle(store.requireUser(request), body.id_token()));
    }

    @DeleteMapping("/google/link")
    public Map<String, Object> unlinkGoogle(HttpServletRequest request) { return auth.me(auth.unlinkGoogle(store.requireUser(request))); }

    @PostMapping("/logout")
    public Map<String, Boolean> logout(HttpServletRequest request, HttpServletResponse response) {
        store.logout(HubSessionService.extractSessionToken(request));
        cookie(response, request, "", Duration.ZERO);
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) { return auth.me(store.requireUser(request)); }

    private Map<String, Object> signedIn(AuthService.SignedIn result, HttpServletRequest request, HttpServletResponse response, boolean includePassword) {
        cookie(response, request, result.token(), Duration.ofDays(props.sessionDays()));
        var out = auth.me(result.user());
        if (includePassword) out.put("password", result.password());
        return out;
    }

    private void cookie(HttpServletResponse response, HttpServletRequest request, String token, Duration age) {
        boolean secure = request.isSecure() || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(HubSessionService.SESSION_COOKIE, token)
                .httpOnly(true).sameSite("Lax").path("/").maxAge(age).secure(secure).build().toString());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<?> invalidBody(MethodArgumentNotValidException ex) {
        var errors = ex.getBindingResult().getFieldErrors().stream().map(e -> Map.of(
                "loc", List.of("body", e.getField()), "msg", e.getDefaultMessage(), "type", "value_error")).toList();
        return ResponseEntity.unprocessableEntity().body(Map.of("detail", errors));
    }
}
