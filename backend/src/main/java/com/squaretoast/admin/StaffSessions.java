package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Slice B9/B10: finds the live staff session behind an {@code X-Staff-Token} on the calling device. */
@Component
class StaffSessions {

    record Live(UUID id, UUID employeeId, String displayName, @Nullable UUID appUserId, Instant expiresAt) {}

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final JdbcClient db;

    StaffSessions(JdbcClient db) {
        this.db = db;
    }

    /** The live session for this token on this device: not revoked or expired, person not archived, still has a job here. */
    @Nullable Live live(DevicePrincipal device, @Nullable String token) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return null;
        }
        return db.sql("""
                select s.id, s.employee_id, e.display_name, e.app_user_id, s.expires_at from staff_session s
                join employee e on e.id = s.employee_id
                where s.token_hash = ? and s.device_id = ? and s.location_id = ? and s.revoked_at is null and s.expires_at > now()
                  and e.archived_at is null
                  and exists (select 1 from employee_job a where a.employee_id = e.id and a.location_id = s.location_id
                              and a.ended_at is null)""")
                .params(sha256(token), device.deviceId(), device.locationId())
                .query((rs, n) -> new Live(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class),
                        rs.getString("display_name"), rs.getObject("app_user_id", UUID.class),
                        rs.getTimestamp("expires_at").toInstant()))
                .optional().orElse(null);
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
