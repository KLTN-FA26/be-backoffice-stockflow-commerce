package com.stockflow.customer;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The contact endpoints through the real security chain: a portal customer reads its own list and no other
 * customer's, and changes none of it; Sales add one. The service-level rules are {@link CustomerContactIntegrationTest}'s.
 */
@SecuredIntegrationTest
class CustomerContactHttpIntegrationTest {

    private static final String CONTACT = """
            {"fullName":"Pham Thi Dung","phone":"0907654321","primary":false}""";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc http;
    private StaffFixtures people;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        people = new StaffFixtures(jdbc, tx, entityManager);
    }

    @Test
    void aPortalCustomerReadsItsOwnContactsOnlyAndChangesNone() throws Exception {
        UUID portalUser = people.staff("CUSTOMER");
        UUID own = customer(portalUser);
        UUID otherUser = people.staff("CUSTOMER");
        UUID other = customer(otherUser);
        UUID sales = people.staff("SALES_STAFF");

        http.asRole(Role.SALES_STAFF, sales, post("/api/v1/customers/" + own + "/contacts")
                .contentType("application/json").content(CONTACT)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.primary").value(true));

        http.asCustomer(portalUser, get("/api/v1/customers/me/contacts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].fullName").value("Pham Thi Dung"));
        http.asCustomer(portalUser, get("/api/v1/customers/" + own + "/contacts")).andExpect(status().isOk());
        http.asCustomer(portalUser, get("/api/v1/customers/" + other + "/contacts"))
                .andExpect(status().isNotFound());
        http.asCustomer(portalUser, post("/api/v1/customers/" + own + "/contacts")
                .contentType("application/json").content(CONTACT)).andExpect(status().isForbidden());
        http.anonymous(get("/api/v1/customers/" + own + "/contacts")).andExpect(status().isUnauthorized());
    }

    private UUID customer(UUID userId) {
        UUID id = Identifiers.newId();
        write("""
                INSERT INTO customer.customer(id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Contact Http Co', ?, 'ACTIVE', 0, now())""", id, userId, "co-" + id + "@example.test");
        return id;
    }

    /** The test's own rows, committed: outside a transaction the connection (auto-commit off) would discard them. */
    private void write(String sql, Object... args) {
        tx.executeWithoutResult(status -> jdbc.update(sql, args));
    }
}
