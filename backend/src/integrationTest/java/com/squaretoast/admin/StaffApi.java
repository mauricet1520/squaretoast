package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Slice B9 test helpers: jobs, people, assignments and PINs through the admin API. */
final class StaffApi {

    final AdminFixture a;

    StaffApi(AdminFixture a) {
        this.a = a;
    }

    static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    static ObjectNode obj() {
        return AdminFixture.JSON.createObjectNode();
    }

    static String etag(HttpResponse<String> r) {
        return r.headers().firstValue("ETag").orElseThrow();
    }

    static ObjectNode jobBody(String name, boolean tipped, boolean manager, boolean supervisor, boolean boh, long defaultWage) {
        return obj().put("name", name).put("tipped", tipped).put("isManager", manager).put("isSupervisor", supervisor)
                .put("boh", boh).put("defaultWageCents", defaultWage);
    }

    HttpResponse<String> createJob(Session s, ObjectNode body) {
        return a.call("POST", "/admin/jobs", body.toString(), s);
    }

    UUID job(Session owner, String name, boolean tipped, boolean manager, boolean supervisor, boolean boh, long defaultWage) {
        HttpResponse<String> r = createJob(owner, jobBody(name, tipped, manager, supervisor, boh, defaultWage));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    /** A plain, untipped job paying {@code wage}. */
    UUID job(Session owner, String name, long wage) {
        return job(owner, name, false, false, false, false, wage);
    }

    static ObjectNode firstJob(UUID job, UUID location, @Nullable Long wage) {
        ObjectNode j = obj().put("jobId", job.toString()).put("locationId", location.toString());
        if (wage != null) {
            j.put("wageCents", wage);
        }
        return j;
    }

    HttpResponse<String> createEmployee(Session s, ObjectNode body) {
        return a.call("POST", "/admin/employees", body.toString(), s);
    }

    /** A person with a first assignment. */
    UUID employee(Session s, String name, UUID job, UUID location, @Nullable Long wage) {
        HttpResponse<String> r = createEmployee(s, obj().put("displayName", name).set("job", firstJob(job, location, wage)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    HttpResponse<String> getEmployee(Session s, UUID employee) {
        return a.call("GET", "/admin/employees/" + employee, null, s);
    }

    HttpResponse<String> patchEmployee(Session s, UUID employee, ObjectNode body) {
        HttpResponse<String> got = getEmployee(s, employee);
        assertThat(got.statusCode()).as(got.body()).isEqualTo(200);
        return a.callIfMatch("PATCH", "/admin/employees/" + employee, body.toString(), s, etag(got));
    }

    HttpResponse<String> assign(Session s, UUID employee, UUID job, UUID location, @Nullable Long wage) {
        return a.call("POST", "/admin/employees/" + employee + "/jobs", firstJob(job, location, wage).toString(), s);
    }

    UUID assigned(Session s, UUID employee, UUID job, UUID location, @Nullable Long wage) {
        HttpResponse<String> r = assign(s, employee, job, location, wage);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    HttpResponse<String> endAssignment(Session s, UUID employee, UUID assignment) {
        return a.call("POST", "/admin/employees/" + employee + "/jobs/" + assignment + "/end", null, s);
    }

    HttpResponse<String> resetPin(Session s, UUID employee) {
        return a.call("POST", "/admin/employees/" + employee + "/pin", null, s);
    }

    String pin(Session s, UUID employee) {
        HttpResponse<String> r = resetPin(s, employee);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        String pin = json(r).get("pin").asString();
        issued.add(pin);
        return pin;
    }

    /** The id of the person's only open assignment at {@code location}. */
    UUID assignmentAt(UUID employee, UUID location) {
        return a.db.sql("select id from employee_job where employee_id = ? and location_id = ? and ended_at is null")
                .params(employee, location).query(UUID.class).single();
    }

    // --- POS sign-in (device token, then the staff token in X-Staff-Token) ---

    HttpResponse<String> signIn(String deviceToken, String pin) {
        return a.send("POST", "/device/staff-session", obj().put("pin", pin).toString(), null, null, deviceToken);
    }

    /** The staff token from a sign-in that must succeed. */
    String staffToken(String deviceToken, String pin) {
        HttpResponse<String> r = signIn(deviceToken, pin);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r).get("token").asString();
    }

    HttpResponse<String> whoAmI(String deviceToken, String staffToken) {
        return a.send("GET", "/device/staff-session", null, null, null, deviceToken, java.util.Map.of("X-Staff-Token", staffToken));
    }

    HttpResponse<String> signOut(String deviceToken, String staffToken) {
        return a.send("DELETE", "/device/staff-session", null, null, null, deviceToken, java.util.Map.of("X-Staff-Token", staffToken));
    }

    private final java.util.Set<String> issued = new java.util.HashSet<>();

    /** A 6-digit PIN this test never issued (every PIN goes through {@link #pin}), so it is wrong for everyone. */
    String unusedPin() {
        for (int i = 0; ; i++) {
            String p = "%06d".formatted(i);
            if (!issued.contains(p)) {
                return p;
            }
        }
    }

    void linkUser(Session owner, UUID employee, AdminFixture.User user) {
        HttpResponse<String> r = patchEmployee(owner, employee, obj().put("appUserId", user.id().toString()));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }
}
