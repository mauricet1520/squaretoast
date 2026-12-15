package com.squaretoast.admin;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B5: price levels ("Airport", "Downtown"). Only PRICE_EDIT over the whole merchant creates, renames or archives
 * one; PRICE_EDIT at a store puts that store on a level. Levels archive, never delete; an archived level is frozen and
 * its prices stop applying (the base price is used again).
 */
@RestController
class PriceLevelsController {

    static final int MAX_NAME = 80;

    record LevelView(UUID id, String name, boolean archived) {}

    record NameRequest(@Nullable String name) {}

    record Created(UUID id) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    PriceLevelsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/price-levels", version = "1")
    List<LevelView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                         @RequestParam(name = "archived", defaultValue = "false") boolean includeArchived) {
        if (access.grants(admin.userId()).stream()
                .noneMatch(g -> g.permissions().contains(Permission.PRICE_EDIT) || g.permissions().contains(Permission.MENU_EDIT))) {
            throw AdminDenied.forbidden();
        }
        return db.sql("""
                select id, name, archived_at is not null as archived from price_level
                where merchant_id = ? and (? or archived_at is null) order by lower(name), id""")
                .params(admin.merchantId(), includeArchived)
                .query((rs, n) -> new LevelView(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("archived")))
                .list();
    }

    @PostMapping(path = "/admin/price-levels", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestBody NameRequest body) {
        String name = validName(body.name());
        requireMerchantPriceEdit(admin);
        UUID id = UUID.randomUUID();
        try {
            db.sql("insert into price_level(id, merchant_id, name) values (?, ?, ?)").params(id, admin.merchantId(), name).update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict();
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "PRICE_LEVEL_CREATED",
                "price_level", id, null, Map.of("name", name)));
        return ResponseEntity.created(URI.create("/api/v1/admin/price-levels/" + id)).body(new Created(id));
    }

    @PatchMapping(path = "/admin/price-levels/{id}", version = "1")
    @Transactional
    LevelView rename(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                     @RequestBody NameRequest body) {
        boolean archived = own(db, admin, id, true);
        requireMerchantPriceEdit(admin);
        if (archived) {
            throw AdminDenied.conflict();
        }
        String name = validName(body.name());
        String old = db.sql("select name from price_level where id = ?").params(id).query(String.class).single();
        if (!name.equals(old)) {
            try {
                db.sql("update price_level set name = ? where id = ?").params(name, id).update();
            } catch (DuplicateKeyException e) {
                throw AdminDenied.conflict();
            }
            audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null,
                    "PRICE_LEVEL_RENAMED", "price_level", id, Map.of("name", old), Map.of("name", name)));
        }
        return new LevelView(id, name, false);
    }

    @PostMapping(path = "/admin/price-levels/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        own(db, admin, id, true);
        requireMerchantPriceEdit(admin);
        int archived = db.sql("update price_level set archived_at = now() where id = ? and archived_at is null").params(id).update();
        if (archived == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null,
                    "PRICE_LEVEL_ARCHIVED", "price_level", id, null, null));
        }
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/admin/locations/{locationId}/price-level/{levelId}", version = "1")
    @Transactional
    ResponseEntity<Void> assign(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID locationId,
                                @PathVariable UUID levelId) {
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        boolean archived = own(db, admin, levelId, true);
        access.requireAtLocation(admin, locationId, Permission.PRICE_EDIT);
        if (archived) {
            throw AdminDenied.conflict();
        }
        @Nullable UUID old = current(locationId);
        if (!levelId.equals(old)) {
            db.sql("update location set price_level_id = ? where id = ?").params(levelId, locationId).update();
            audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()), null,
                    "LOCATION_PRICE_LEVEL_SET", "location", locationId, old == null ? null : Map.of("priceLevelId", old),
                    Map.of("priceLevelId", levelId)));
        }
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping(path = "/admin/locations/{locationId}/price-level", version = "1")
    @Transactional
    ResponseEntity<Void> unassign(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID locationId) {
        access.requireAtLocation(admin, locationId, Permission.PRICE_EDIT);
        @Nullable UUID old = current(locationId);
        if (old != null) {
            db.sql("update location set price_level_id = null where id = ?").params(locationId).update();
            audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()), null,
                    "LOCATION_PRICE_LEVEL_REMOVED", "location", locationId, Map.of("priceLevelId", old), null));
        }
        return ResponseEntity.noContent().build();
    }

    /** Whether the level is archived; 404 unless it is inside the caller's merchant. {@code lock} takes a row lock. */
    static boolean own(JdbcClient db, AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql("select archived_at is not null from price_level where id = ? and merchant_id = ?" + (lock ? " for update" : ""))
                .params(id, admin.merchantId()).query(Boolean.class).optional().orElseThrow(AdminDenied::notFound);
    }

    private @Nullable UUID current(UUID locationId) {
        db.sql("select id from location where id = ? for update").params(locationId).query(UUID.class).single();
        return db.sql("select price_level_id from location where id = ? and price_level_id is not null").params(locationId)
                .query(UUID.class).optional().orElse(null);
    }

    private void requireMerchantPriceEdit(AdminPrincipal admin) {
        if (!access.at(admin, ScopeKind.MERCHANT, admin.merchantId()).contains(Permission.PRICE_EDIT)) {
            throw AdminDenied.forbidden();
        }
    }

    private static String validName(@Nullable String raw) {
        String name = raw == null ? "" : raw.strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw AdminDenied.badRequest();
        }
        return name;
    }
}
