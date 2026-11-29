package com.stockflow.customer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.Role;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.TestTokens;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens K-1 (HOP-DONG-API-1 §C-K): the customer list's {@code responsibleToMe} (owned or covered today,
 * QUYET-DINH B4) and {@code coveredByMe} (covered only; it wins when both are set) beside the older {@code mine}, which
 * keeps meaning "the stored owner is me". Each test makes its own salespeople and customers and looks only at those:
 * the database is shared.
 */
@SecuredIntegrationTest
class CustomerListReachIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext context;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired Clock clock;

    private SalesOwners people;

    @BeforeEach
    void setUp() {
        people = new SalesOwners(context);
    }

    private UUID customerOwnedBy(UUID owner) {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        people.own(customer, owner);
        return customer;
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }

    private JsonNode page(UUID user, Role role, String query) throws Exception {
        String body = mvc.perform(get("/api/v1/customers" + query).param("size", "200")
                        .header("Authorization", TestTokens.bearer(decoder, user, role)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("data");
    }

    private List<UUID> ids(UUID user, Role role, String query) throws Exception {
        List<UUID> ids = new ArrayList<>();
        page(user, role, query).path("items").forEach(row -> ids.add(UUID.fromString(row.path("customerId").asText())));
        return ids;
    }

    @Test
    @DisplayName("K-1 owner: responsibleToMe lists the owner's customers and not another salesperson's; coveredByMe "
            + "does not list their own; mine is still the stored owner")
    void anOwnerSeesTheirOwnCustomers() throws Exception {
        UUID owner = people.salesperson();
        UUID mine = customerOwnedBy(owner);
        UUID someoneElses = customerOwnedBy(people.salesperson());

        assertThat(ids(owner, Role.SALES_STAFF, "?responsibleToMe=true")).contains(mine).doesNotContain(someoneElses);
        assertThat(ids(owner, Role.SALES_STAFF, "?coveredByMe=true")).doesNotContain(mine);
        assertThat(ids(owner, Role.SALES_STAFF, "?mine=true")).contains(mine).doesNotContain(someoneElses);
    }

    @Test
    @DisplayName("K-1 cover: the stand-in's coveredByMe lists the absent owner's customers only, responsibleToMe adds "
            + "their own; with both set coveredByMe wins; mine keeps only the stored owner's")
    void aCoverSeesTheCoveredCustomers() throws Exception {
        UUID owner = people.salesperson();
        UUID standIn = people.salesperson();
        UUID covered = customerOwnedBy(owner);
        UUID own = customerOwnedBy(standIn);
        people.cover(owner, standIn, today());

        assertThat(ids(standIn, Role.SALES_STAFF, "?coveredByMe=true")).contains(covered).doesNotContain(own);
        assertThat(ids(standIn, Role.SALES_STAFF, "?responsibleToMe=true")).contains(covered, own);
        assertThat(ids(standIn, Role.SALES_STAFF, "?responsibleToMe=true&coveredByMe=true"))
                .as("coveredByMe wins").contains(covered).doesNotContain(own);
        assertThat(ids(standIn, Role.SALES_STAFF, "?mine=true")).as("mine is the stored owner only")
                .contains(own).doesNotContain(covered);
    }

    @Test
    @DisplayName("K-1 manager: answers for nobody in particular, so responsibleToMe is an empty page - not every "
            + "customer")
    void aManagersResponsibleToMeIsEmpty() throws Exception {
        UUID manager = people.account("SALES_MANAGER");
        customerOwnedBy(people.salesperson());

        JsonNode none = page(manager, Role.SALES_MANAGER, "?responsibleToMe=true");

        assertThat(none.path("items")).isEmpty();
        assertThat(none.path("totalElements").asLong()).isZero();
        assertThat(page(manager, Role.SALES_MANAGER, "").path("totalElements").asLong()).as("without it, all")
                .isPositive();
    }

    @Test
    @DisplayName("K-1 empty set: a salesperson who covers nobody gets an empty page for coveredByMe, never the whole "
            + "list (the query itself is skipped: CustomerServiceImplTest)")
    void anEmptyReachIsAnEmptyPage() throws Exception {
        UUID alone = people.salesperson();
        customerOwnedBy(people.salesperson());

        JsonNode none = page(alone, Role.SALES_STAFF, "?coveredByMe=true");

        assertThat(none.path("items")).isEmpty();
        assertThat(none.path("totalElements").asLong()).isZero();
        assertThat(page(alone, Role.SALES_STAFF, "?responsibleToMe=true").path("totalElements").asLong()).isZero();
    }
}
