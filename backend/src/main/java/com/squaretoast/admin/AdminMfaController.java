package com.squaretoast.admin;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Slice B1b: the code step of login, re-enrolling, recovery codes and an owner's MFA reset. */
@RestController
class AdminMfaController {

    private static final Map<String, String> INVALID = Map.of("error", "invalid_code");

    record CodeRequest(@Nullable String code, @Nullable String recoveryCode) {}

    record Verified(UUID userId, UUID merchantId, String csrfToken) {}

    record ResetDone(String setupLink) {}

    private final MfaService mfa;

    AdminMfaController(MfaService mfa) {
        this.mfa = mfa;
    }

    /** Pending session + code: a new session (new cookie, new CSRF token); the pending one ends. */
    @PostMapping(path = "/admin/session/mfa", version = "1")
    ResponseEntity<Object> verify(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                  @RequestBody CodeRequest body, HttpServletRequest request) {
        return switch (mfa.verify(admin, body.code(), body.recoveryCode(), request.getRemoteAddr())) {
            case MfaService.Ok ok -> ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, AdminSessionController.cookie(ok.token(), Duration.ofHours(12)).toString())
                    .body(new Verified(ok.userId(), ok.merchantId(), ok.csrf()));
            case MfaService.Limited l -> ResponseEntity.status(429)
                    .header(HttpHeaders.RETRY_AFTER, Integer.toString(l.retryAfterSeconds())).body(INVALID);
            case MfaService.NotPending n -> ResponseEntity.status(409).build();
            default -> ResponseEntity.status(401).body(INVALID);
        };
    }

    @PostMapping(path = "/admin/me/mfa/enroll", version = "1")
    ResponseEntity<Object> enroll(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                  @RequestBody CodeRequest body, HttpServletRequest request) {
        return answer(mfa.startEnroll(admin, body.code(), body.recoveryCode(), request.getRemoteAddr()));
    }

    @PostMapping(path = "/admin/me/mfa/enroll/confirm", version = "1")
    ResponseEntity<Object> confirm(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                   @RequestBody CodeRequest body, HttpServletRequest request) {
        return answer(mfa.confirmEnroll(admin, body.code(), request.getRemoteAddr()));
    }

    @PostMapping(path = "/admin/me/mfa/recovery-codes", version = "1")
    ResponseEntity<Object> recoveryCodes(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                         @RequestBody CodeRequest body, HttpServletRequest request) {
        return answer(mfa.renewRecoveryCodes(admin, body.code(), body.recoveryCode(), request.getRemoteAddr()));
    }

    @PostMapping(path = "/admin/users/{id}/mfa-reset", version = "1")
    ResponseEntity<ResetDone> reset(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new ResetDone(mfa.reset(admin, id)));
    }

    private static ResponseEntity<Object> answer(MfaService.Result r) {
        return switch (r) {
            case MfaService.Enrolling e -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(e);
            case MfaService.Codes c -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(c);
            case MfaService.Limited l -> ResponseEntity.status(429)
                    .header(HttpHeaders.RETRY_AFTER, Integer.toString(l.retryAfterSeconds())).build();
            case MfaService.NothingToConfirm n -> ResponseEntity.status(409).build();
            default -> ResponseEntity.status(403).build();
        };
    }
}
