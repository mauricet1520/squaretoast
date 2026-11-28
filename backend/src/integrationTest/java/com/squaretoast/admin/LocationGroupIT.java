package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Slice B4: owners group locations; groups archive, never delete, and an archived group's grants stop applying. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class LocationGroupIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID east;
    UUID west;
    UUID north;
    User owner;
    Session ownerSession;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        north = a.location(merchant);
        owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        ownerSession = a.session(owner);
    }

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private static String createBody(String name, UUID... locations) {
        ObjectNode b = AdminFixture.JSON.createObjectNode().put("name", name);
        ArrayNode ids = b.putArray("locationIds");
        for (UUID l : locations) {
            ids.add(l.toString());
        }
        return b.toString();
    }

    private HttpResponse<String> create(Session s, String name, UUID... locations) {
        return a.call("POST", "/admin/location-groups", createBody(name, locations), s);
    }

    private UUID created(String name, UUID... locations) {
        HttpResponse<String> r = create(ownerSession, name, locations);
        assertThat(r.statusCode()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private static List<String> locationIds(JsonNode group) {
        List<String> out = new ArrayList<>();
        group.get("locationIds").forEach(n -> out.add(n.asString()));
        return out;
    }

    private long events(String action) {
        return a.count("select count(*) from audit_event where merchant_id = ? and action = ?", merchant, action);
    }

    @Test
    void ownerCreatesRenamesAndArchives() {
        UUID coast = created("Coast", east, west);

        HttpResponse<String> got = a.call("GET", "/admin/location-groups/" + coast, null, ownerSession);
        assertThat(got.statusCode()).isEqualTo(200);
        assertThat(json(got).get("name").asString()).isEqualTo("Coast");
        assertThat(locationIds(json(got))).containsExactlyInAnyOrder(east.toString(), west.toString());
        assertThat(json(got).get("archived").asBoolean()).isFalse();

        HttpResponse<String> renamed = a.call("PATCH", "/admin/location-groups/" + coast, "{\"name\":\"West Coast\"}", ownerSession);
        assertThat(renamed.statusCode()).isEqualTo(200);
        assertThat(json(renamed).get("name").asString()).isEqualTo("West Coast");
        assertThat(a.call("PATCH", "/admin/location-groups/" + coast, "{\"name\":\"  \"}", ownerSession).statusCode())
                .isEqualTo(400);
        assertThat(a.call("PATCH", "/admin/location-groups/" + coast, "{\"name\":\"" + "x".repeat(81) + "\"}", ownerSession)
                .statusCode()).isEqualTo(400);

        assertThat(a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + north, null, ownerSession).statusCode())
                .isEqualTo(204);
        assertThat(a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + north, null, ownerSession).statusCode())
                .as("adding twice is harmless").isEqualTo(204);
        assertThat(a.call("DELETE", "/admin/location-groups/" + coast + "/locations/" + east, null, ownerSession).statusCode())
                .isEqualTo(204);
        assertThat(locationIds(json(a.call("GET", "/admin/location-groups/" + coast, null, ownerSession))))
                .containsExactlyInAnyOrder(west.toString(), north.toString());

        assertThat(a.call("POST", "/admin/location-groups/" + coast + "/archive", null, ownerSession).statusCode()).isEqualTo(204);
        assertThat(json(a.call("GET", "/admin/location-groups/" + coast, null, ownerSession)).get("archived").asBoolean()).isTrue();
    }

    @Test
    void archiveHidesFromTargetsButKeepsHistory() {
        UUID coast = created("Coast", east, west);
        a.call("POST", "/admin/location-groups/" + coast + "/archive", null, ownerSession);

        assertThat(a.count("select count(*) from location_group where id = ?", coast)).as("never deleted").isEqualTo(1);
        assertThat(a.count("select count(*) from location_group_member where group_id = ?", coast)).isEqualTo(2);

        HttpResponse<String> list = a.call("GET", "/admin/location-groups", null, ownerSession);
        assertThat(list.body()).doesNotContain(coast.toString());
        HttpResponse<String> all = a.call("GET", "/admin/location-groups?archived=true", null, ownerSession);
        assertThat(all.body()).contains(coast.toString());

        assertThat(a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + north, null, ownerSession).statusCode())
                .as("no new members").isEqualTo(409);
        assertThat(a.call("PATCH", "/admin/location-groups/" + coast, "{\"name\":\"Again\"}", ownerSession).statusCode())
                .isEqualTo(409);
        User gm = a.user(merchant);
        assertThat(a.call("POST", "/admin/role-grants", AdminFixture.grantBody(gm.id(), a.roleId("GM"), "GROUP", coast),
                ownerSession).statusCode()).as("no new grants").isEqualTo(409);
    }

    @Test
    void archivedGroupGrantsNoLongerApply() {
        UUID coast = created("Coast", east);
        User gm = a.user(merchant);
        a.grant(gm, "GM", "GROUP", coast);
        Session s = a.session(gm);
        assertThat(a.call("GET", "/admin/locations/" + east, null, s).statusCode()).isEqualTo(200);

        a.call("POST", "/admin/location-groups/" + coast + "/archive", null, ownerSession);

        assertThat(a.call("GET", "/admin/locations/" + east, null, s).statusCode()).isEqualTo(403);
        assertThat(a.call("GET", "/admin/locations", null, s).body()).doesNotContain(east.toString());
    }

    @Test
    void anArchivedGroupsAdminKeepsNoPowerAtTheGroupItself() {
        UUID coast = created("Coast", east);
        User admin = a.user(merchant);
        a.grant(admin, "GROUP_ADMIN", "GROUP", coast);
        User hire = a.user(merchant);
        UUID hireGrant = a.grant(hire, "STAFF", "GROUP", coast);
        Session s = a.session(admin);
        assertThat(a.call("GET", "/admin/location-groups/" + coast, null, s).statusCode()).isEqualTo(200);

        a.call("POST", "/admin/location-groups/" + coast + "/archive", null, ownerSession);

        assertThat(a.call("GET", "/admin/location-groups/" + coast, null, s).statusCode()).isEqualTo(403);
        assertThat(a.call("GET", "/admin/location-groups?archived=true", null, s).body()).doesNotContain(coast.toString());
        assertThat(a.call("GET", "/admin/users", null, s).statusCode()).isEqualTo(403);
        assertThat(a.call("DELETE", "/admin/role-grants/" + hireGrant, null, s).statusCode()).isEqualTo(403);
        assertThat(a.call("DELETE", "/admin/role-grants/" + hireGrant, null, ownerSession).statusCode())
                .as("the owner can still clean up").isEqualTo(204);
    }

    @Test
    void foreignLocationIs404EvenForANonOwner() {
        UUID foreignLoc = a.location(a.merchant());
        User gm = a.user(merchant);
        a.grant(gm, "GM", "LOCATION", east);

        HttpResponse<String> r = create(a.session(gm), "Mixed", foreignLoc);
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).isEmpty();
    }

    @Test
    void groupAdminCannotAddALocationToTheirOwnGroup() {
        UUID coast = created("Coast", east);
        User admin = a.user(merchant);
        a.grant(admin, "GROUP_ADMIN", "GROUP", coast);
        Session s = a.session(admin);

        assertThat(a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + west, null, s).statusCode()).isEqualTo(403);
        assertThat(a.call("PATCH", "/admin/location-groups/" + coast, "{\"name\":\"Mine\"}", s).statusCode()).isEqualTo(403);
        assertThat(a.call("POST", "/admin/location-groups/" + coast + "/archive", null, s).statusCode()).isEqualTo(403);
        assertThat(create(s, "Another", east).statusCode()).isEqualTo(403);
        assertThat(a.count("select count(*) from location_group_member where group_id = ?", coast)).isEqualTo(1);
    }

    @Test
    void locationInOtherMerchantRejected() {
        UUID otherMerchant = a.merchant();
        UUID foreignLoc = a.location(otherMerchant);
        UUID foreignGroup = a.group(otherMerchant, foreignLoc);
        UUID coast = created("Coast", east);
        long before = a.count("select count(*) from location_group where merchant_id = ?", merchant);

        HttpResponse<String> r = create(ownerSession, "Mixed", east, foreignLoc);
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).isEmpty();
        assertThat(a.count("select count(*) from location_group where merchant_id = ?", merchant)).as("nothing written")
                .isEqualTo(before);

        assertThat(a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + foreignLoc, null, ownerSession).statusCode())
                .isEqualTo(404);
        assertThat(a.call("GET", "/admin/location-groups/" + foreignGroup, null, ownerSession).statusCode()).isEqualTo(404);
        assertThat(a.call("PATCH", "/admin/location-groups/" + foreignGroup, "{\"name\":\"Taken\"}", ownerSession).statusCode())
                .isEqualTo(404);
        assertThat(a.call("POST", "/admin/location-groups/" + foreignGroup + "/archive", null, ownerSession).statusCode())
                .isEqualTo(404);
    }

    @Test
    void duplicateLiveNameIs409ButArchivedNameIsReusable() {
        UUID coast = created("Coast", east);
        assertThat(create(ownerSession, "coast", west).statusCode()).as("case-insensitive").isEqualTo(409);

        a.call("POST", "/admin/location-groups/" + coast + "/archive", null, ownerSession);
        assertThat(create(ownerSession, "Coast", west).statusCode()).isEqualTo(201);
        assertThat(create(ownerSession, "", west).statusCode()).isEqualTo(400);
    }

    @Test
    void nonOwnerSeesOnlyTheirGroups() {
        UUID coast = created("Coast", east);
        UUID inland = created("Inland", west);
        User gm = a.user(merchant);
        a.grant(gm, "GM", "GROUP", coast);
        Session s = a.session(gm);

        HttpResponse<String> list = a.call("GET", "/admin/location-groups", null, s);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains(coast.toString()).doesNotContain(inland.toString());
        assertThat(a.call("GET", "/admin/location-groups/" + inland, null, s).statusCode()).isEqualTo(403);

        assertThat(a.call("GET", "/admin/location-groups", null, ownerSession).body())
                .contains(coast.toString()).contains(inland.toString());
    }

    @Test
    void everyChangeWritesOneAuditEvent() {
        UUID coast = created("Coast", east);
        a.call("PATCH", "/admin/location-groups/" + coast, "{\"name\":\"West Coast\"}", ownerSession);
        a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + west, null, ownerSession);
        a.call("PUT", "/admin/location-groups/" + coast + "/locations/" + west, null, ownerSession); // no change, no event
        a.call("DELETE", "/admin/location-groups/" + coast + "/locations/" + east, null, ownerSession);
        a.call("POST", "/admin/location-groups/" + coast + "/archive", null, ownerSession);

        assertThat(events("GROUP_CREATED")).isEqualTo(1);
        assertThat(events("GROUP_RENAMED")).isEqualTo(1);
        assertThat(events("GROUP_MEMBER_ADDED")).isEqualTo(1);
        assertThat(events("GROUP_MEMBER_REMOVED")).isEqualTo(1);
        assertThat(events("GROUP_ARCHIVED")).isEqualTo(1);
        assertThat(a.count("""
                select count(*) from audit_event where action = 'GROUP_RENAMED' and entity_id = ?
                  and before ->> 'name' = 'Coast' and after ->> 'name' = 'West Coast'""", coast)).isEqualTo(1);
    }
}
