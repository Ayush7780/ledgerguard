package dev.ledgerguard.security;

import com.jayway.jsonpath.JsonPath;
import dev.ledgerguard.IntegrationTest;
import dev.ledgerguard.payment.Payment;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityTest extends IntegrationTest {
    @Autowired Users users;

    @Test
    void aRealLoginTokenGivesAccessToTheOwnersDataOnly() throws Exception {
        UUID mine = merchant(1000);
        UUID theirs = merchant(1000);
        String username = "shop-" + UUID.randomUUID();
        users.create(username, "a-long-test-password", Users.Role.MERCHANT, mine);

        http.perform(login(username, "wrong-password")).andExpect(status().isUnauthorized());
        http.perform(login("nobody", "a-long-test-password")).andExpect(status().isUnauthorized());
        String token = JsonPath.read(http.perform(login(username, "a-long-test-password")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.token");

        http.perform(get("/api/accounts/" + mine).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        http.perform(get("/api/accounts/" + theirs).header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
        http.perform(get("/api/accounts/" + mine).header("Authorization", "Bearer " + token + "x")).andExpect(status().isUnauthorized());
    }

    @Test
    void merchantsCannotTouchOtherMerchantsPayments() throws Exception {
        UUID mine = merchant(1000);
        UUID theirs = merchant(1000);
        Payment payment = pay(theirs, "acme", 100);
        http.perform(get("/api/payments/" + payment.id()).with(as("MERCHANT", mine))).andExpect(status().isNotFound());
        http.perform(post("/api/payments").with(as("MERCHANT", mine)).header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantAccountId\":\"%s\",\"beneficiary\":\"a\",\"amount\":5}".formatted(theirs)))
                .andExpect(status().isNotFound());
    }

    @Test
    void eachRoleReachesOnlyItsOwnEndpoints() throws Exception {
        String approve = "/api/investigations/" + UUID.randomUUID() + "/approve";
        http.perform(get("/api/breaks")).andExpect(status().isUnauthorized());
        http.perform(get("/api/breaks").with(as("MERCHANT", merchant(1)))).andExpect(status().isForbidden());
        http.perform(get("/api/breaks").with(as("OPERATOR", null))).andExpect(status().isOk());
        http.perform(post(approve).with(as("OPERATOR", null)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        http.perform(post(approve).with(as("APPROVER", null)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound()); // allowed through, but no such investigation
        http.perform(post("/api/accounts").with(as("APPROVER", null)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"x\",\"openingBalance\":1}")).andExpect(status().isForbidden());
        http.perform(get("/actuator/metrics").with(as("OPERATOR", null))).andExpect(status().isForbidden());
    }

    @Test
    void passwordFreeDemoSignInDoesNotExistOutsideTheDemoProfile() throws Exception {
        http.perform(post("/api/demo/token/APPROVER")).andExpect(status().isNotFound());
    }

    private static org.springframework.test.web.servlet.RequestBuilder login(String username, String password) {
        return post("/api/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"%s\",\"password\":\"%s\"}".formatted(username, password));
    }
}
