package com.squaretoast.admin;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/** Slice B10 test helpers: the POS time clock (device token plus staff token) and offline punch replays. */
final class TimeApi {

    final AdminFixture a;

    TimeApi(AdminFixture a) {
        this.a = a;
    }

    /** {@code kind} is in, out, break/start or break/end. */
    HttpResponse<String> punch(String device, String staff, String kind, UUID clientId, @Nullable UUID jobId) {
        ObjectNode b = StaffApi.obj().put("clientId", clientId.toString());
        if (jobId != null) {
            b.put("jobId", jobId.toString());
        }
        return punch(device, staff, kind, b);
    }

    HttpResponse<String> punch(String device, String staff, String kind, ObjectNode body) {
        return a.send("POST", "/device/time-clock/" + kind, body.toString(), null, null, device, Map.of("X-Staff-Token", staff));
    }

    HttpResponse<String> punch(String device, String staff, String kind) {
        return punch(device, staff, kind, UUID.randomUUID(), null);
    }

    HttpResponse<String> status(String device, String staff) {
        return a.send("GET", "/device/time-clock", null, null, null, device, Map.of("X-Staff-Token", staff));
    }

    /** {@code kind} is IN, OUT, BREAK_START or BREAK_END. */
    HttpResponse<String> offline(String device, UUID clientId, UUID employee, String kind, @Nullable UUID jobId,
                                 Instant deviceTime, Instant queuedAt) {
        ObjectNode b = StaffApi.obj().put("clientId", clientId.toString()).put("employeeId", employee.toString())
                .put("kind", kind).put("deviceTime", deviceTime.toString()).put("queuedAt", queuedAt.toString());
        if (jobId != null) {
            b.put("jobId", jobId.toString());
        }
        return a.send("POST", "/device/time-clock/offline", b.toString(), null, null, device);
    }

    long entries(UUID employee) {
        return a.count("select count(*) from time_entry where employee_id = ?", employee);
    }

    long openEntries(UUID employee) {
        return a.count("select count(*) from time_entry where employee_id = ? and clock_out is null and voided_at is null",
                employee);
    }
}
