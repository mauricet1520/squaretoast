package com.squaretoast.admin;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
 * Slice B4: location groups. Only someone with LOCATION_EDIT and STAFF_MANAGE over the whole merchant (the owner)
 * changes them: adding a location to a group silently widens every grant on that group, so a group admin must not
 * be able to grow their own reach. Groups archive, never delete; an archived group is frozen and its grants stop
 * reaching its locations.
 */
@RestController
class AdminLocationGroupsController {

    static final int MAX_NAME = 80;

    record GroupView(UUID id, String name, boolean archived, List<UUID> locationIds) {}

    record CreateRequest(@Nullable String name, @Nullable List<UUID> locationIds) {}

    record RenameRequest(@Nullable String name) {}

    record Created(UUID id) {}

    private record Row(UUID id, String name, boolean archived) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    AdminLocationGroupsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/location-groups", version = "1")
    List<GroupView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                         @RequestParam(name = "archived", defaultValue = "false") boolean includeArchived) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        boolean wholeMerchant = !access.at(grants, admin, ScopeKind.MERCHANT, admin.merchantId()).isEmpty();
        Set<UUID> mine = groupGrants(grants);
        return db.sql("""
                select id, name, archived_at is not null as archived from location_group
                where merchant_id = ? and (? or archived_at is null) order by lower(name), id""")
                .params(admin.merchantId(), includeArchived).query(AdminLocationGroupsController::row).list().stream()
                .filter(g -> wholeMerchant || mine.contains(g.id()))
                .map(this::view).toList();
    }

    @GetMapping(path = "/admin/location-groups/{id}", version = "1")
    GroupView get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Row g = own(admin, id, false);
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        if (access.at(grants, admin, ScopeKind.MERCHANT, admin.merchantId()).isEmpty() && !groupGrants(grants).contains(id)) {
            throw AdminDenied.forbidden();
        }
        return view(g);
    }

    @PostMapping(path = "/admin/location-groups", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                   @RequestBody CreateRequest body) {
        Set<UUID> locations = new LinkedHashSet<>(body.locationIds() == null ? List.of() : body.locationIds());
        for (UUID l : locations) {
            access.requireOwnScope(admin, ScopeKind.LOCATION, l); // foreign ids are 404 before any 403
        }
        requireGroupManager(admin);
        String name = validName(body.name());
        UUID id = UUID.randomUUID();
        try {
            db.sql("insert into location_group(id, merchant_id, name) values (?, ?, ?)").params(id, admin.merchantId(), name).update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict(); // a live group already has this name
        }
        for (UUID l : locations) {
            db.sql("insert into location_group_member(group_id, location_id) values (?, ?)").params(id, l).update();
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "GROUP_CREATED",
                "location_group", id, null, Map.of("name", name, "locationIds", List.copyOf(locations))));
        return ResponseEntity.created(URI.create("/api/v1/admin/location-groups/" + id)).body(new Created(id));
    }

    @PatchMapping(path = "/admin/location-groups/{id}", version = "1")
    @Transactional
    GroupView rename(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                     @RequestBody RenameRequest body) {
        Row g = own(admin, id, true);
        requireGroupManager(admin);
        requireLive(g);
        String name = validName(body.name());
        if (!name.equals(g.name())) {
            try {
                db.sql("update location_group set name = ? where id = ?").params(name, id).update();
            } catch (DuplicateKeyException e) {
                throw AdminDenied.conflict();
            }
            audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "GROUP_RENAMED",
                    "location_group", id, Map.of("name", g.name()), Map.of("name", name)));
        }
        return view(own(admin, id, false));
    }

    @PutMapping(path = "/admin/location-groups/{id}/locations/{locationId}", version = "1")
    @Transactional
    ResponseEntity<Void> addMember(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                   @PathVariable UUID locationId) {
        Row g = own(admin, id, true);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        requireGroupManager(admin);
        requireLive(g);
        int added = db.sql("insert into location_group_member(group_id, location_id) values (?, ?) on conflict do nothing")
                .params(id, locationId).update();
        if (added == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()), null,
                    "GROUP_MEMBER_ADDED", "location_group", id, null, Map.of("locationId", locationId)));
        }
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping(path = "/admin/location-groups/{id}/locations/{locationId}", version = "1")
    @Transactional
    ResponseEntity<Void> removeMember(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                      @PathVariable UUID locationId) {
        Row g = own(admin, id, true);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        requireGroupManager(admin);
        requireLive(g);
        int removed = db.sql("delete from location_group_member where group_id = ? and location_id = ?")
                .params(id, locationId).update();
        if (removed == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()), null,
                    "GROUP_MEMBER_REMOVED", "location_group", id, Map.of("locationId", locationId), null));
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping(path = "/admin/location-groups/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        own(admin, id, true);
        requireGroupManager(admin);
        int archived = db.sql("update location_group set archived_at = now() where id = ? and archived_at is null")
                .params(id).update();
        if (archived == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "GROUP_ARCHIVED",
                    "location_group", id, null, null));
        }
        return ResponseEntity.noContent().build();
    }

    /** LOCATION_EDIT and STAFF_MANAGE over the whole merchant, else 403. */
    private void requireGroupManager(AdminPrincipal admin) {
        Set<Permission> held = access.at(admin, ScopeKind.MERCHANT, admin.merchantId());
        if (!held.contains(Permission.LOCATION_EDIT) || !held.contains(Permission.STAFF_MANAGE)) {
            throw AdminDenied.forbidden();
        }
    }

    private static void requireLive(Row g) {
        if (g.archived()) {
            throw AdminDenied.conflict(); // archived groups are frozen
        }
    }

    private static String validName(@Nullable String raw) {
        String name = raw == null ? "" : raw.strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw AdminDenied.badRequest();
        }
        return name;
    }

    private static Set<UUID> groupGrants(List<PermissionResolver.Grant> grants) {
        Set<UUID> out = new java.util.HashSet<>();
        for (PermissionResolver.Grant g : grants) {
            if (g.kind() == ScopeKind.GROUP) {
                out.add(g.scopeId());
            }
        }
        return out;
    }

    /** The group, inside the caller's merchant, else 404. {@code lock} takes a row lock for a change. */
    private Row own(AdminPrincipal admin, UUID id, boolean lock) {
        Optional<Row> g = db.sql("select id, name, archived_at is not null as archived from location_group where id = ? and merchant_id = ?"
                        + (lock ? " for update" : ""))
                .params(id, admin.merchantId()).query(AdminLocationGroupsController::row).optional();
        return g.orElseThrow(AdminDenied::notFound);
    }

    private GroupView view(Row g) {
        List<UUID> members = db.sql("select location_id from location_group_member where group_id = ? order by location_id")
                .params(g.id()).query(UUID.class).list();
        return new GroupView(g.id(), g.name(), g.archived(), members);
    }

    private static Row row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("archived"));
    }
}
