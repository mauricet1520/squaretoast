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

    /**
     * A paid check at {@code location} with one payment carrying {@code tipCents}. {@code soldOn} null is a guest order,
     * dated by when it was opened ({@code localOpened}, New York). Returns the payment id.
     */
    UUID tip(UUID location, String localOpened, @org.jspecify.annotations.Nullable String soldOn, long tipCents, String status) {
        UUID order = UUID.randomUUID();
        UUID check = UUID.randomUUID();
        UUID payment = UUID.randomUUID();
        a.db.sql("""
                insert into orders(id, location_id, fulfillment_channel, status, opened_at, sold_on)
                values (?, ?, 'DINE_IN', 'CLOSED', ?, ?::date)""")
                .params(java.util.Arrays.asList(order, location, java.sql.Timestamp.from(TimeApi.ny(localOpened)), soldOn))
                .update();
        a.db.sql("insert into guest_check(id, order_id, label, status) values (?, ?, 'A', 'PAID')").params(check, order).update();
        a.db.sql("""
                insert into payment(id, check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', 'CARD_PRESENT', ?, ?, 'USD', ?, ?)""")
                .params(payment, check, 5000 + tipCents, tipCents, status, UUID.randomUUID()).update();
        return payment;
    }

    /** A succeeded POS tip sold on the day of {@code localOpened}. */
    UUID tip(UUID location, String localOpened, long tipCents) {
        return tip(location, localOpened, localOpened.substring(0, 10), tipCents, "SUCCEEDED");
    }

    HttpResponse<String> list(AdminFixture.Session s, UUID location, String from, String to) {
        return a.call("GET", "/admin/tip-pools?location=" + location + "&from=" + from + "&to=" + to, null, s);
    }
}
