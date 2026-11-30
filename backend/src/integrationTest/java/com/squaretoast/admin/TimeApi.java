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

    // --- manager edits and the week preview (B10c) ---

    /** A wall-clock time in New York, where AdminFixture puts every store. */
    static Instant ny(String localDateTime) {
        return java.time.LocalDateTime.parse(localDateTime).atZone(java.time.ZoneId.of("America/New_York")).toInstant();
    }

    HttpResponse<String> add(AdminFixture.Session s, UUID employee, UUID job, UUID location, Instant in, @Nullable Instant out,
                             @Nullable String reason) {
        ObjectNode b = StaffApi.obj().put("employeeId", employee.toString()).put("jobId", job.toString())
                .put("locationId", location.toString()).put("clockIn", in.toString());
        if (out != null) {
            b.put("clockOut", out.toString());
        }
        if (reason != null) {
            b.put("reason", reason);
        }
        return a.call("POST", "/admin/time-entries", b.toString(), s);
    }

    /** An entry added by a manager who may; returns its id. */
    UUID added(AdminFixture.Session s, UUID employee, UUID job, UUID location, String localIn, String localOut) {
        HttpResponse<String> r = add(s, employee, job, location, ny(localIn), ny(localOut), "missed punch");
        org.assertj.core.api.Assertions.assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(StaffApi.json(r).get("id").asString());
    }

    long version(UUID entry) {
        return a.count("select version from time_entry where id = ?", entry);
    }

    HttpResponse<String> patch(AdminFixture.Session s, UUID entry, ObjectNode body) {
        return a.callIfMatch("PATCH", "/admin/time-entries/" + entry, body.toString(), s, "\"" + version(entry) + "\"");
    }

    HttpResponse<String> voidEntry(AdminFixture.Session s, UUID entry, @Nullable String reason) {
        ObjectNode b = StaffApi.obj();
        if (reason != null) {
            b.put("reason", reason);
        }
        return a.call("POST", "/admin/time-entries/" + entry + "/void", b.toString(), s);
    }

    HttpResponse<String> list(AdminFixture.Session s, UUID location, String fromDate, String toDate) {
        return a.call("GET", "/admin/time-entries?location=" + location + "&from=" + fromDate + "&to=" + toDate, null, s);
    }

    HttpResponse<String> week(AdminFixture.Session s, UUID location, String weekStart) {
        return a.call("GET", "/admin/labor/week?location=" + location + "&weekStart=" + weekStart, null, s);
    }

    /** The preview row for one person. */
    tools.jackson.databind.JsonNode weekRow(AdminFixture.Session s, UUID location, String weekStart, UUID employee) {
        HttpResponse<String> r = week(s, location, weekStart);
        org.assertj.core.api.Assertions.assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return StaffApi.json(r).get("people").valueStream().filter(p -> p.get("employeeId").asString().equals(employee.toString()))
                .findFirst().orElseThrow();
    }

    HttpResponse<String> lockThrough(AdminFixture.Session s, String date) {
        return a.call("PATCH", "/admin/time-settings", StaffApi.obj().put("timeLockedThrough", date).toString(), s);
    }

    /** A break written straight to the table (the POS makes them live; here we need exact lengths). */
    void breakIn(UUID entry, String localStart, String localEnd, boolean declaredUnpaid) {
        a.db.sql("insert into time_break(id, time_entry_id, started_at, ended_at, declared_unpaid) values (?, ?, ?, ?, ?)")
                .params(UUID.randomUUID(), entry, java.sql.Timestamp.from(ny(localStart)), java.sql.Timestamp.from(ny(localEnd)),
                        declaredUnpaid).update();
    }
}
