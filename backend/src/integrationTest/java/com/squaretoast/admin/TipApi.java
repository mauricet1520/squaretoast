package com.squaretoast.admin;

import java.net.http.HttpResponse;
import java.util.UUID;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Slice B11 test helpers: a store's tip-pool policy, the day's preview and close. */
final class TipApi {

    final AdminFixture a;

    TipApi(AdminFixture a) {
        this.a = a;
    }

    /** {@code jobsAndPoints} alternates job id and points, e.g. {@code server, 10, busser, 5}. */
    static ObjectNode policy(String basis, Object... jobsAndPoints) {
        ObjectNode b = StaffApi.obj().put("basis", basis);
        ArrayNode jobs = b.putArray("jobs");
        for (int i = 0; i < jobsAndPoints.length; i += 2) {
            jobs.addObject().put("jobId", jobsAndPoints[i].toString()).put("points", (Integer) jobsAndPoints[i + 1]);
        }
        return b;
    }

    HttpResponse<String> putPolicy(AdminFixture.Session s, UUID location, ObjectNode body) {
        return a.call("PUT", "/admin/tip-policy?location=" + location, body.toString(), s);
    }

    HttpResponse<String> getPolicy(AdminFixture.Session s, UUID location) {
        return a.call("GET", "/admin/tip-policy?location=" + location, null, s);
    }

    /** The id of the policy now in force. */
    UUID policyId(AdminFixture.Session s, UUID location, ObjectNode body) {
        HttpResponse<String> r = putPolicy(s, location, body);
        org.assertj.core.api.Assertions.assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return UUID.fromString(StaffApi.json(r).get("id").asString());
    }

    HttpResponse<String> preview(AdminFixture.Session s, UUID location, String date) {
        return a.call("GET", "/admin/tip-pools/preview?location=" + location + "&date=" + date, null, s);
    }

    HttpResponse<String> close(AdminFixture.Session s, UUID location, String date, UUID policy) {
        ObjectNode b = StaffApi.obj().put("locationId", location.toString()).put("date", date).put("policyId", policy.toString());
        return a.call("POST", "/admin/tip-pools/close", b.toString(), s);
    }

    HttpResponse<String> list(AdminFixture.Session s, UUID location, String from, String to) {
        return a.call("GET", "/admin/tip-pools?location=" + location + "&from=" + from + "&to=" + to, null, s);
    }
}
