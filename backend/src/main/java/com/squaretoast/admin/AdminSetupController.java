package com.squaretoast.admin;

import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B1c: the one-time setup page posts here. No session: the invite token in the body is the credential
 * (the page reads it from the URL fragment, so it never travels in a URL).
 */
@RestController
class AdminSetupController {

    record StartRequest(@Nullable String token) {}

    record FinishRequest(@Nullable String token, @Nullable String password, @Nullable String displayName,
                         @Nullable String code) {}

    record Done(List<String> recoveryCodes) {}

    private final OwnerInvites invites;

    AdminSetupController(OwnerInvites invites) {
        this.invites = invites;
    }

    @PostMapping(path = "/admin/setup/start", version = "1")
    ResponseEntity<OwnerInvites.Started> start(@RequestBody StartRequest body) {
        return invites.start(body.token()).map(s -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(s)).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping(path = "/admin/setup/finish", version = "1")
    ResponseEntity<Done> finish(@RequestBody FinishRequest body) {
        return switch (invites.finish(body.token(), body.password(), body.displayName(), body.code())) {
            case OwnerInvites.Finished f -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Done(f.recoveryCodes()));
            case OwnerInvites.Gone g -> ResponseEntity.notFound().build();
            case OwnerInvites.BadInput b -> ResponseEntity.badRequest().build();
            case OwnerInvites.WrongProof w -> ResponseEntity.status(401).build();
            case OwnerInvites.Conflict c -> ResponseEntity.status(409).build();
        };
    }
}
