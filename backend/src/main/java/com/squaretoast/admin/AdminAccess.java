package com.squaretoast.admin;

import com.squaretoast.admin.PermissionResolver.Grant;
import java.sql.Array;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Slice B2: loads a user's grants and answers "may this user do X here?". Every target is first resolved inside
 * the caller's own merchant (taken from the session); a target outside it is reported as not found.
 */
@Service
class AdminAccess {

    private final JdbcClient db;

    AdminAccess(JdbcClient db) {
        this.db = db;
    }

    static Set<Permission> rolePermissions(@Nullable String systemKey, @Nullable Array custom) throws SQLException {
        if (systemKey != null) {
            return SystemRole.valueOf(systemKey).permissions();
        }
        EnumSet<Permission> out = EnumSet.noneOf(Permission.class);
        if (custom != null) {
            for (Object p : (Object[]) custom.getArray()) {
                out.add(Permission.valueOf((String) p));
            }
        }
        return out;
    }

    List<Grant> grants(UUID userId) {
        return db.sql("""
                select g.scope_kind, g.scope_id, r.system_key,
                       array_remove(array_agg(rp.permission), null) as perms
                from role_grant g join role r on r.id = g.role_id
                left join role_permission rp on rp.role_id = r.id
                left join location_group lg on g.scope_kind = 'GROUP' and lg.id = g.scope_id
                where g.user_id = ? and lg.archived_at is null -- a grant on an archived group gives nothing (B4)
                group by g.id, g.scope_kind, g.scope_id, r.system_key""")
                .params(userId)
                .query((rs, n) -> new Grant(ScopeKind.valueOf(rs.getString("scope_kind")), rs.getObject("scope_id", UUID.class),
                        rolePermissions(rs.getString("system_key"), rs.getArray("perms"))))
                .list();
    }

    /** The live groups a location belongs to. An archived group no longer carries its grants to its locations (B4). */
    Set<UUID> groupsOf(UUID locationId) {
        return new HashSet<>(db.sql("""
                select m.group_id from location_group_member m join location_group g on g.id = m.group_id
                where m.location_id = ? and g.archived_at is null""")
                .params(locationId).query(UUID.class).list());
    }

    /** Locks the group row, so a grant and an archive of the same group cannot interleave. */
    boolean groupArchived(UUID groupId) {
        return db.sql("select archived_at is not null from location_group where id = ? for update").params(groupId)
                .query(Boolean.class).optional().orElse(false);
    }

    /** 404 unless the scope exists inside the caller's merchant. */
    void requireOwnScope(AdminPrincipal p, ScopeKind kind, UUID scopeId) {
        boolean own = switch (kind) {
            case MERCHANT -> scopeId.equals(p.merchantId());
            case GROUP -> exists("select count(*) from location_group where id = ? and merchant_id = ?", scopeId, p.merchantId());
            case LOCATION -> exists("select count(*) from location where id = ? and merchant_id = ?", scopeId, p.merchantId());
        };
        if (!own) {
            throw AdminDenied.notFound();
        }
    }

    /**
     * The caller's permissions at a store; 404 for a store of another business, or one no grant of the caller's covers
     * (so a manager of one store cannot learn about another).
     */
    Set<Permission> atVisibleStore(AdminPrincipal p, UUID store) {
        requireOwnScope(p, ScopeKind.LOCATION, store);
        List<Grant> grants = grants(p.userId());
        Set<UUID> groups = groupsOf(store);
        boolean covered = grants.stream().anyMatch(g -> switch (g.kind()) {
            case MERCHANT -> g.scopeId().equals(p.merchantId());
            case GROUP -> groups.contains(g.scopeId());
            case LOCATION -> g.scopeId().equals(store);
        });
        if (!covered) {
            throw AdminDenied.notFound();
        }
        return PermissionResolver.atScope(grants, p.merchantId(), ScopeKind.LOCATION, store, groups);
    }

    Set<Permission> at(AdminPrincipal p, ScopeKind kind, UUID scopeId) {
        return at(grants(p.userId()), p, kind, scopeId);
    }

    Set<Permission> at(List<Grant> grants, AdminPrincipal p, ScopeKind kind, UUID scopeId) {
        Set<UUID> groups = kind == ScopeKind.LOCATION ? groupsOf(scopeId) : Set.of();
        return PermissionResolver.atScope(grants, p.merchantId(), kind, scopeId, groups);
    }

    /** 404 for a location outside the caller's merchant, 403 if the caller lacks {@code needed} there. */
    void requireAtLocation(AdminPrincipal p, UUID locationId, @Nullable Permission needed) {
        requireOwnScope(p, ScopeKind.LOCATION, locationId);
        Set<Permission> held = at(p, ScopeKind.LOCATION, locationId);
        if (needed == null ? held.isEmpty() : !held.contains(needed)) {
            throw AdminDenied.forbidden();
        }
    }

    /**
     * What a POS user may do at a store, now: their linked back-office user's rights there, capped to
     * {@link StaffSessionController#POS_SAFE}. No link, or a disabled user, gives none.
     */
    Set<Permission> posPermissions(@Nullable UUID user, UUID merchant, UUID store) {
        if (user == null || db.sql("select count(*) from app_user where id = ? and merchant_id = ? and disabled_at is null")
                .params(user, merchant).query(Long.class).single() == 0) {
            return EnumSet.noneOf(Permission.class);
        }
        Set<Permission> held = PermissionResolver.atScope(grants(user), merchant, ScopeKind.LOCATION, store, groupsOf(store));
        held.retainAll(StaffSessionController.POS_SAFE);
        return held;
    }

    /** Holds OWNER over the whole business (not just the same permissions, as a group admin does). */
    boolean isOwner(AdminPrincipal p) {
        return exists("""
                select count(*) from role_grant g join role r on r.id = g.role_id
                where g.user_id = ? and r.system_key = 'OWNER' and g.scope_kind = 'MERCHANT' and g.scope_id = ?""",
                p.userId(), p.merchantId());
    }

    private boolean exists(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single() > 0;
    }
}
