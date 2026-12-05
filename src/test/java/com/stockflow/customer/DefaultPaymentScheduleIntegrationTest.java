package com.stockflow.customer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.CustomerPaymentSchedules;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.PaymentMilestone;
import com.stockflow.customer.api.SaveCreditTermsCommand;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 4B-1 (kltn-docs 18 §3, §4 steps 2 and 5, BR-03, BR-04; 14 BR-13; 15 BR-12): a customer's default payment schedule over
 * HTTP - Sales sets it, the shares adding up to 100; an installment after delivery only on credit accounting approved,
 * proposed by Sales and approved by accounting (or set by accounting, approved as saved), audited; that credit is not
 * taken away while the schedule uses it; nothing set reads as everything on signing (4B-10: customers have no payment
 * terms of their own).
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false"})
class DefaultPaymentScheduleIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired CustomerService customers;
    @Autowired CustomerPaymentSchedules schedules;
    @Autowired ApplicationContext context;

    private UUID user() {
        return tx.execute(s -> ReferenceRows.user(entityManager));
    }

    private UUID customer() {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
                VALUES (?, 'Cong ty Lich Thanh Toan', ?, 'ACTIVE', 0, NOW())""", id, "schedule-" + id + "@example.com"));
        return id;
    }

    private String bearer(UUID user, String role) {
        String value = UUID.randomUUID().toString();
        when(decoder.decode(value)).thenReturn(Jwt.withTokenValue(value).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + value;
    }

    private ResultActions save(UUID customer, String role, String body) throws Exception {
        return save(customer, user(), role, body);
    }

    private ResultActions save(UUID customer, UUID by, String role, String body) throws Exception {
        return mvc.perform(put("/api/v1/customers/" + customer + "/payment-schedule")
                .header("Authorization", bearer(by, role)).contentType("application/json").content(body));
    }

    private ResultActions approve(UUID customer, UUID by, String role, long version) throws Exception {
        return mvc.perform(post("/api/v1/customers/" + customer + "/payment-schedule/approval")
                .header("Authorization", bearer(by, role)).contentType("application/json")
                .content("{\"expectedVersion\":" + version + "}"));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private JsonNode read(UUID customer, String role) throws Exception {
        return data(mvc.perform(get("/api/v1/customers/" + customer + "/payment-schedule")
                .header("Authorization", bearer(user(), role))).andExpect(status().isOk()));
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private static String schedule(Long version, String... lines) {
        return scheduleWithNote(version, null, lines);
    }

    private static String scheduleWithNote(Long version, String note, String... lines) {
        return "{\"installments\":[" + String.join(",", lines) + "]"
                + (note == null ? "" : ",\"note\":\"" + note + "\"")
                + (version == null ? "" : ",\"expectedVersion\":" + version) + "}";
    }

    private static String line(String name, String percent, String milestone, Integer days) {
        return "{\"name\":\"" + name + "\",\"percent\":" + percent + ",\"milestone\":\"" + milestone + "\""
                + (days == null ? "" : ",\"dueDays\":" + days) + "}";
    }

    /** The credit as accounting sets it: {@code limit} with 30 days to pay when {@code credit}, else neither. */
    private com.stockflow.customer.api.CreditTerms terms(UUID customer, boolean credit, String limit, Long version) {
        return customers.saveCreditTerms(new SaveCreditTermsCommand(customer,
                limit == null ? null : new BigDecimal(limit), credit ? 30 : null, null, user(), version));
    }

    private static ErrorCode refusal(Runnable action) {
        Throwable refused = catchThrowable(action::run);
        assertThat(refused).isInstanceOf(BusinessException.class);
        return ((BusinessException) refused).errorCode();
    }

    @Test
    @DisplayName("Sales sets a schedule at signing and before delivery; nothing set is everything on signing; the "
            + "shares add up to 100 with two decimals at most; a change needs the version read")
    void salesSetsTheSchedule() throws Exception {
        UUID customer = customer();
        JsonNode none = read(customer, "SALES_STAFF");
        assertThat(none.path("configured").asBoolean()).isFalse();
        assertThat(none.path("version").asLong()).isEqualTo(-1);
        assertThat(none.path("installments")).singleElement().satisfies(i -> {
            assertThat(i.path("milestone").asText()).isEqualTo("ON_SIGNING");
            assertThat(i.path("percent").decimalValue()).isEqualByComparingTo("100");
        });

        save(customer, "SALES_STAFF", schedule(null, line("Đặt cọc", "30", "ON_SIGNING", 0),
                line("Trước giao", "60", "BEFORE_DELIVERY", 0))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        save(customer, "SALES_STAFF", schedule(null, line("Đặt cọc", "33.333", "ON_SIGNING", 0),
                line("Trước giao", "66.667", "BEFORE_DELIVERY", 0))).andExpect(status().isBadRequest());
        save(customer, "SALES_STAFF", schedule(-1L, line("Đặt cọc", "33.33", "ON_SIGNING", 0),
                line("Trước giao", "66.67", "BEFORE_DELIVERY", 3))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.approvedBy").doesNotExist());
        JsonNode set = read(customer, "ACCOUNTANT");
        assertThat(set.path("installments")).hasSize(2);
        assertThat(set.path("installments").get(1).path("dueDays").asInt()).isEqualTo(3);

        // A second "first" schedule from someone who did not read this one: 409, not a silent overwrite.
        save(customer, "SALES_STAFF", schedule(null, line("Ký", "100", "ON_SIGNING", 0)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        save(customer, "SALES_STAFF", schedule(set.path("version").asLong() + 5, line("Ký", "100", "ON_SIGNING", 0)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        mvc.perform(get("/api/v1/customers/" + customer + "/payment-schedule")
                .header("Authorization", bearer(user(), "WAREHOUSE_STAFF"))).andExpect(status().isForbidden());
        save(customer, "WAREHOUSE_STAFF", schedule(set.path("version").asLong(), line("Ký", "100", "ON_SIGNING", 0)))
                .andExpect(status().isForbidden());

        // A customer with credit but nobody set a schedule for: still everything on signing - never credit unless
        // accounting approves a schedule (15 BR-12). Until 4B-10 a deposit customer's terms read as their deposit on
        // signing and the rest before delivery; customers have no payment terms of their own any more.
        UUID withCredit = customer();
        terms(withCredit, true, "50000000", null);
        assertThat(schedules.defaultPaymentSchedule(withCredit).installments())
                .extracting(i -> i.milestone() + " " + i.percent().stripTrailingZeros().toPlainString())
                .containsExactly("ON_SIGNING 100");
    }

    @Test
    @DisplayName("after delivery: only on approved credit (a limit of 0 is none); Sales proposes, accounting approves "
            + "what it read, audited; the note may change, the installments not without approval again")
    void salesProposesAccountingApproves() throws Exception {
        UUID customer = customer();
        String credit = schedule(null, line("Ký", "30", "ON_SIGNING", 0), line("Công nợ", "70", "AFTER_DELIVERY", null));
        save(customer, "SALES_STAFF", credit).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PAYMENT_SCHEDULE_NEEDS_CREDIT"));
        var zero = terms(customer, true, "0", null);
        save(customer, "ACCOUNTANT", credit).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PAYMENT_SCHEDULE_NEEDS_CREDIT"));
        terms(customer, true, "50000000", zero.version());

        UUID sales = user();
        JsonNode proposed = data(save(customer, sales, "SALES_STAFF", credit).andExpect(status().isOk()));
        assertThat(absent(proposed.path("approvedBy"))).isTrue();
        assertThat(proposed.path("installments").get(1).path("dueDays").asInt())
                .as("the credit term, by default").isEqualTo(30);
        assertThat(schedules.defaultPaymentSchedule(customer).awaitingApproval()).isTrue();
        long version = proposed.path("version").asLong();

        approve(customer, user(), "SALES_MANAGER", version).andExpect(status().isForbidden());
        UUID accountant = user();
        approve(customer, accountant, "ACCOUNTANT", version + 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        JsonNode approved = data(approve(customer, accountant, "ACCOUNTANT", version).andExpect(status().isOk()));
        assertThat(approved.path("approvedBy").asText()).isEqualTo(accountant.toString());
        assertThat(approved.path("setBy").asText()).isEqualTo(sales.toString());
        assertThat(data(approve(customer, user(), "ACCOUNTANT", approved.path("version").asLong())
                .andExpect(status().isOk())).path("approvedBy").asText()).isEqualTo(accountant.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = "
                + "'customer-payment-schedule' AND resource_id = ? AND action = 'APPROVE'", Long.class,
                customer.toString())).isPositive();

        // The note only: still approved. A share changed by Sales: it awaits accounting again.
        JsonNode noted = data(save(customer, "SALES_STAFF", scheduleWithNote(approved.path("version").asLong(),
                "giao trong tuần", line("Ký", "30", "ON_SIGNING", 0), line("Công nợ", "70", "AFTER_DELIVERY", 30)))
                .andExpect(status().isOk()));
        assertThat(noted.path("approvedBy").asText()).isEqualTo(accountant.toString());
        JsonNode changed = data(save(customer, "SALES_STAFF", schedule(noted.path("version").asLong(),
                line("Ký", "40", "ON_SIGNING", 0), line("Công nợ", "60", "AFTER_DELIVERY", 30)))
                .andExpect(status().isOk()));
        assertThat(absent(changed.path("approvedBy"))).isTrue();

        // An accountant's own schedule is approved as they save it.
        UUID other = user();
        JsonNode own = data(save(customer, other, "ACCOUNTANT", schedule(changed.path("version").asLong(),
                line("Ký", "20", "ON_SIGNING", 0), line("Công nợ", "80", "AFTER_DELIVERY", 45)))
                .andExpect(status().isOk()));
        assertThat(own.path("approvedBy").asText()).isEqualTo(other.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE resource_type = "
                + "'customer-payment-schedule' AND resource_id = ? AND action = 'UPDATE'", Long.class,
                customer.toString())).isGreaterThanOrEqualTo(3);
    }

    @Test
    @DisplayName("the credit is not taken away - nor lowered to 0 - while the schedule pays after delivery; terms that "
            + "do not hold are refused as such first; with the schedule back to signing it may go")
    void creditStaysWhileUsed() throws Exception {
        UUID customer = customer();
        var terms = terms(customer, true, "50000000", null);
        JsonNode set = data(save(customer, "ACCOUNTANT", schedule(null, line("Ký", "30", "ON_SIGNING", 0),
                line("Công nợ", "70", "AFTER_DELIVERY", 30))).andExpect(status().isOk()));

        assertThat(refusal(() -> terms(customer, false, null, terms.version())))
                .isEqualTo(ErrorCode.PAYMENT_SCHEDULE_NEEDS_CREDIT);
        assertThat(refusal(() -> terms(customer, true, "0", terms.version())))
                .isEqualTo(ErrorCode.PAYMENT_SCHEDULE_NEEDS_CREDIT);
        assertThat(refusal(() -> terms(customer, true, null, terms.version())))
                .as("credit without a limit is wrong terms, whatever the schedule")
                .isNotEqualTo(ErrorCode.PAYMENT_SCHEDULE_NEEDS_CREDIT);
        assertThat(customers.creditTerms(customer).creditLimit()).isEqualByComparingTo("50000000");

        // Nothing to approve on a schedule paying on signing; no schedule at all is not found.
        JsonNode back = data(save(customer, "SALES_STAFF", schedule(set.path("version").asLong(),
                line("Ký", "100", "ON_SIGNING", 0))).andExpect(status().isOk()));
        assertThat(absent(back.path("approvedBy"))).isTrue();
        approve(customer, user(), "ACCOUNTANT", back.path("version").asLong()).andExpect(status().isBadRequest());
        approve(customer(), user(), "ACCOUNTANT", 0).andExpect(status().isNotFound());
        terms(customer, false, null, terms.version());
        assertThat(customers.creditTerms(customer).creditLimit()).as("credit withdrawn").isNull();
        assertThat(schedules.defaultPaymentSchedule(customer).installments()).singleElement()
                .satisfies(i -> assertThat(i.milestone()).isEqualTo(PaymentMilestone.ON_SIGNING));
    }

    // ---- role screens S-1..S-3 (HOP-DONG-API-1 §C-S) ---------------------------------------------------------------

    private static final String ON_CREDIT = schedule(null, line("Ký", "30", "ON_SIGNING", 0),
            line("Công nợ", "70", "AFTER_DELIVERY", 30));

    private SalesOwners people() {
        return new SalesOwners(context);
    }

    /** A customer with approved credit, so a schedule paying after delivery may be saved for it. */
    private UUID customerOnCredit() {
        UUID customer = customer();
        terms(customer, true, "50000000", null);
        return customer;
    }

    private ResultActions queue(UUID by, String role, String query) throws Exception {
        return mvc.perform(get("/api/v1/customers/payment-schedules" + query).header("Authorization",
                bearer(by, role)));
    }

    /** The queue's rows of these customers, in the order the page lists them. */
    private List<JsonNode> rowsOf(ResultActions page, List<UUID> customers) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        data(page.andExpect(status().isOk())).path("items").forEach(row -> {
            if (customers.contains(UUID.fromString(row.path("customerId").asText()))) {
                rows.add(row);
            }
        });
        return rows;
    }

    /** The schedule last changed {@code days} days into 2090: later means higher in the queue. */
    private void stamp(UUID customer, int days) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.default_payment_schedule SET last_modified_at = "
                + "'2090-01-01T00:00:00Z'::timestamptz + ? * interval '1 day' WHERE customer_id = ?", days, customer));
    }

    private void setAt(UUID customer, String instant) {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.default_payment_schedule SET set_at = ?::timestamptz "
                + "WHERE customer_id = ?", instant, customer));
    }

    private static List<UUID> customerIds(List<JsonNode> rows) {
        return rows.stream().map(row -> UUID.fromString(row.path("customerId").asText())).toList();
    }

    @Test
    @DisplayName("S-2 strict mode (BR-S12): a salesperson saving the schedule of another salesperson's customer is "
            + "refused 409 CUSTOMER_OWNED_BY_OTHER_SALES, and nothing is saved")
    void salesOfAnotherOwnersCustomerIsRefused() throws Exception {
        SalesOwners people = people();
        UUID owner = people.salesperson();
        UUID other = people.salesperson();
        UUID customer = customerOnCredit();
        people.own(customer, owner);

        save(customer, other, "SALES_STAFF", ON_CREDIT).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_OWNED_BY_OTHER_SALES"));

        assertThat(schedules.defaultPaymentSchedule(customer).configured()).isFalse();
    }

    @Test
    @DisplayName("S-2: the owner saves a schedule paying after delivery - 200, awaiting accounting, with who set it by "
            + "name; the JSON carries awaitingApproval and paysAfterDelivery")
    void salesSaveForOwnCustomerAwaitsAccounting() throws Exception {
        SalesOwners people = people();
        UUID owner = people.salesperson();
        UUID customer = customerOnCredit();
        people.own(customer, owner);

        JsonNode saved = data(save(customer, owner, "SALES_STAFF", ON_CREDIT).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.awaitingApproval").value(true))
                .andExpect(jsonPath("$.data.paysAfterDelivery").value(true)));

        assertThat(saved.path("setBy").asText()).isEqualTo(owner.toString());
        assertThat(saved.path("setByName").asText()).isEqualTo("test-" + owner);
        assertThat(absent(saved.path("approvedBy"))).isTrue();
        assertThat(absent(saved.path("approvedByName"))).isTrue();
    }

    @Test
    @DisplayName("S-2: the accountant's own save is approved as saved (awaitingApproval=false), for any salesperson's "
            + "customer - strict mode is for those without :APPROVE")
    void accountantsSaveIsApproved() throws Exception {
        SalesOwners people = people();
        UUID customer = customerOnCredit();
        people.own(customer, people.salesperson());
        UUID accountant = user();

        JsonNode saved = data(save(customer, accountant, "ACCOUNTANT", ON_CREDIT).andExpect(status().isOk()));

        assertThat(saved.path("awaitingApproval").asBoolean()).isFalse();
        assertThat(saved.path("paysAfterDelivery").asBoolean()).isTrue();
        assertThat(saved.path("approvedBy").asText()).isEqualTo(accountant.toString());
        assertThat(saved.path("approvedByName").asText()).isEqualTo("test-" + accountant);
    }

    @Test
    @DisplayName("KE-HOACH §0 Q4 (V20270130000100): the Sales Manager reads the schedule (200) but no longer sets it "
            + "(403)")
    void salesManagerReadsButNoLongerSets() throws Exception {
        UUID customer = customerOnCredit();

        save(customer, "SALES_MANAGER", ON_CREDIT).andExpect(status().isForbidden());

        JsonNode read = read(customer, "SALES_MANAGER");
        assertThat(read.path("configured").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("S-1: the JSON carries awaitingApproval and paysAfterDelivery even when both are false (nothing set)")
    void theResponseCarriesAwaitingApprovalAndPaysAfterDelivery() throws Exception {
        JsonNode unset = read(customer(), "SALES_STAFF");

        assertThat(unset.has("awaitingApproval")).isTrue();
        assertThat(unset.path("awaitingApproval").asBoolean()).isFalse();
        assertThat(unset.has("paysAfterDelivery")).isTrue();
        assertThat(unset.path("paysAfterDelivery").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("S-3: accounting's queue lists only the schedules awaiting approval, the one changed last first "
            + "(SORT-FIFO-0303: it was the oldest setAt first), with the "
            + "customer and its Sales owner by name; awaitingApproval=false lists the others; responsibleToMe keeps "
            + "the caller's customers")
    void theQueueListsOnlyAwaitingSchedulesChangedLastFirst() throws Exception {
        SalesOwners people = people();
        UUID owner = people.salesperson();
        UUID older = customerOnCredit();
        UUID newer = customerOnCredit();
        UUID approved = customerOnCredit();
        UUID onSigning = customer();
        UUID notMine = customerOnCredit();
        people.own(older, owner);
        people.own(newer, owner);
        save(newer, owner, "SALES_STAFF", ON_CREDIT).andExpect(status().isOk());
        save(older, owner, "SALES_STAFF", ON_CREDIT).andExpect(status().isOk());
        save(approved, user(), "ACCOUNTANT", ON_CREDIT).andExpect(status().isOk());
        save(onSigning, "SALES_STAFF", schedule(null, line("Ký", "100", "ON_SIGNING", 0))).andExpect(status().isOk());
        save(notMine, "SALES_STAFF", ON_CREDIT).andExpect(status().isOk());
        // The queue is ordered by when each schedule was last changed (SORT-COL-0303), not by the day it was set: stamped
        // in 2090 - the order they were saved in is "newer", "older", "approved", "onSigning", "notMine" - so they head
        // the first page whatever other tests left. The set day is out of it: it is set the other way round.
        setAt(older, "2001-01-01T00:00:00Z");
        setAt(newer, "2001-01-02T00:00:00Z");
        setAt(notMine, "2001-01-03T00:00:00Z");
        setAt(approved, "2001-01-01T00:00:00Z");
        setAt(onSigning, "2001-01-02T00:00:00Z");
        stamp(newer, 1);
        stamp(older, 2);
        stamp(approved, 3);
        stamp(onSigning, 4);
        stamp(notMine, 5);
        List<UUID> ours = List.of(older, newer, approved, onSigning, notMine);
        UUID accountant = user();

        // Without awaitingApproval the queue lists every schedule, the one changed last first.
        assertThat(customerIds(rowsOf(queue(accountant, "ACCOUNTANT", "?size=100"), ours)))
                .containsExactly(notMine, onSigning, approved, older, newer);
        List<JsonNode> rows = rowsOf(queue(accountant, "ACCOUNTANT", "?awaitingApproval=true&size=100"), ours);
        assertThat(customerIds(rows)).containsExactly(notMine, older, newer);
        assertThat(data(queue(accountant, "ACCOUNTANT", "?awaitingApproval=true&size=100")).path("items"))
                .allSatisfy(row -> assertThat(row.path("schedule").path("awaitingApproval").asBoolean()).isTrue());
        JsonNode first = rows.get(1);   // the owner's, changed after notMine's: notMine heads the queue
        assertThat(first.path("salesOwnerId").asText()).isEqualTo(owner.toString());
        assertThat(first.path("salesOwnerName").asText()).isEqualTo("test-" + owner);
        assertThat(first.path("customerName").asText()).isEqualTo("Cong ty Lich Thanh Toan");
        assertThat(first.path("customerCode").asText()).isNotBlank();
        assertThat(first.path("schedule").path("setByName").asText()).isEqualTo("test-" + owner);
        assertThat(first.path("schedule").path("paysAfterDelivery").asBoolean()).isTrue();

        assertThat(customerIds(rowsOf(queue(accountant, "ACCOUNTANT", "?awaitingApproval=false&size=100"), ours)))
                .containsExactly(onSigning, approved);
        assertThat(customerIds(rowsOf(queue(owner, "SALES_STAFF", "?responsibleToMe=true&size=100"), ours)))
                .as("the owner's own customers only, whatever their schedule awaits").containsExactly(older, newer);
        queue(accountant, "ACCOUNTANT", "?responsibleToMe=true").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.totalElements").value(0));
        queue(accountant, "ACCOUNTANT", "?size=101").andExpect(status().isBadRequest());
    }

    /**
     * Review BN-4: the row names the customer's working owner today, as the order progress read does
     * ({@code ResponsibleSales}), not the id stored on the customer - which still names an owner who left.
     */
    @Test
    @DisplayName("S-3: the queue names no owner for a customer whose owner left (locked), and the owner while a cover "
            + "acts for them")
    void theQueueNamesTheWorkingOwnerOnly() throws Exception {
        SalesOwners people = people();
        UUID gone = people.salesperson();
        UUID away = people.salesperson();
        UUID ofTheGone = customerOnCredit();
        UUID ofTheAway = customerOnCredit();
        people.own(ofTheGone, gone);
        people.own(ofTheAway, away);
        save(ofTheGone, gone, "SALES_STAFF", ON_CREDIT).andExpect(status().isOk());
        save(ofTheAway, away, "SALES_STAFF", ON_CREDIT).andExpect(status().isOk());
        setAt(ofTheGone, "2001-01-01T00:00:00Z");
        setAt(ofTheAway, "2001-01-01T00:00:01Z");
        people.cover(away, people.salesperson(), BusinessCalendar.date(java.time.Instant.now()));
        people.lock(gone);
        assertThat(jdbc.queryForObject("SELECT sales_owner_id FROM customer.customer WHERE id = ?", UUID.class,
                ofTheGone)).as("the stored owner still names who left").isEqualTo(gone);

        List<JsonNode> rows = rowsOf(queue(user(), "ACCOUNTANT", "?size=100"), List.of(ofTheGone, ofTheAway));

        assertThat(customerIds(rows)).as("changed last first: the away owner's schedule was saved last")
                .containsExactly(ofTheAway, ofTheGone);
        assertThat(rows.get(1).path("salesOwnerId").asText(null)).as("an owner who left answers for nobody").isNull();
        assertThat(rows.get(1).path("salesOwnerName").asText(null)).isNull();
        assertThat(rows.get(0).path("salesOwnerId").asText()).as("the owner, though a cover acts today")
                .isEqualTo(away.toString());
    }

    @Test
    @DisplayName("S-1..S-3 are back office only: a portal token is refused 403")
    void aPortalTokenIsRefused() throws Exception {
        UUID customer = customerOnCredit();
        UUID portal = user();

        mvc.perform(get("/api/v1/customers/" + customer + "/payment-schedule")
                .header("Authorization", bearer(portal, "CUSTOMER"))).andExpect(status().isForbidden());
        save(customer, portal, "CUSTOMER", ON_CREDIT).andExpect(status().isForbidden());
        queue(portal, "CUSTOMER", "").andExpect(status().isForbidden());
    }
}
