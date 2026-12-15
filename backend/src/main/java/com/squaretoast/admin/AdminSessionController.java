package com.squaretoast.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Slice B1: {@code /admin/session} logs in (password step; B1b adds the code step), says who you are, and logs out. */
@RestController
class AdminSessionController {

    /** The one body every failed login gets: wrong password, unknown email and disabled user look the same. */
    private static final Map<String, String> INVALID = Map.of("error", "invalid_credentials");

    record LoginRequest(@Nullable String email, @Nullable String password) {}

    record LoginResponse(UUID userId, UUID merchantId, String csrfToken, boolean mfaRequired, boolean mfaEnrolled) {}

    /** B19: the grants let the admin web hide what the user cannot use; every call is still checked server-side. */
    record GrantView(ScopeKind scopeKind, UUID scopeId, Set<Permission> permissions) {}

    /** {@code owner}: holds the business-wide Owner role (B19d), which a group admin with the same permissions does not. */
    record MeView(UUID userId, UUID merchantId, String email, String displayName, boolean pending, boolean mfaEnrolled,
                  List<GrantView> grants, boolean owner) {}

    private final AdminSessions sessions;
    private final AdminAccess access;

    AdminSessionController(AdminSessions sessions, AdminAccess access) {
        this.sessions = sessions;
        this.access = access;
    }

    @PostMapping(path = "/admin/session", version = "1")
    ResponseEntity<Object> login(@RequestBody LoginRequest body, HttpServletRequest request) {
        AdminSessions.Result r = sessions.login(body.email(), body.password(), request.getRemoteAddr());
        return switch (r) {
            case AdminSessions.Ok ok -> ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, cookie(ok.token(), Duration.ofMinutes(5)).toString())
                    .body(new LoginResponse(ok.userId(), ok.merchantId(), ok.csrf(), true, ok.mfaEnrolled()));
            case AdminSessions.Limited l -> ResponseEntity.status(429)
                    .header(HttpHeaders.RETRY_AFTER, Integer.toString(l.retryAfterSeconds())).body(INVALID);
            case AdminSessions.Invalid i -> ResponseEntity.status(401).body(INVALID);
        };
    }

    @GetMapping(path = "/admin/session", version = "1")
    MeView me(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin) {
        AdminSessions.Me me = sessions.me(admin);
        // A pending (password-only) session holds nothing until the second step.
        List<GrantView> grants = me.pending() ? List.of() : access.grants(admin.userId()).stream()
                .map(g -> new GrantView(g.kind(), g.scopeId(), g.permissions())).toList();
        return new MeView(me.userId(), me.merchantId(), me.email(), me.displayName(), me.pending(), me.mfaEnrolled(), grants,
                !me.pending() && access.isOwner(admin));
    }

    @DeleteMapping(path = "/admin/session", version = "1")
    ResponseEntity<Void> logout(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin) {
        sessions.logout(admin);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    static ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(AdminAuthFilter.COOKIE, value)
                .httpOnly(true).secure(true).sameSite("Strict").path("/api").maxAge(maxAge).build();
    }
}
