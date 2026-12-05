package com.stockflow.payment;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.FinanceFigures;
import com.stockflow.payment.api.PaymentQueues;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.service.BankTransactionService;
import com.stockflow.payment.internal.service.PaymentReceiptService;
import com.stockflow.payment.internal.service.RefundService;
import com.stockflow.support.Await;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestPdfs;
import com.stockflow.support.TestTokens;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The bank ledger, "Sổ dòng tiền" (owner decision 2026-12-05), against the real database with SePay faked: outgoing
 * transfers kept and matched to the refunds the Accountant recorded (before and after the transfer, void releasing it),
 * the opening balance the Accountant types, the ledger's numbers over seeded transactions of known sums, its checks, the
 * Excel file and who may read or type what - all through HTTP and the real security chain.
 *
 * <p>Every test works in days of its own in the past and on an account number no other test uses, and removes what it
 * kept first, so the figures are exactly its own whatever else ran in the same database. SePay's webhook is built and
 * signed here; its transaction API is a WireMock server.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true",
        "stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false",
        "stockflow.payment.bank-feed.enabled=true",
        "stockflow.payment.bank-feed.account-number=" + BankLedgerIntegrationTest.ACCOUNT,
        "stockflow.payment.company-bank.bank-name=Vietcombank",
        "stockflow.payment.bank-feed.webhook.hmac-secret=" + BankLedgerIntegrationTest.SECRET,
        "stockflow.payment.bank-feed.api.token=test-api-token",
        "stockflow.payment.bank-feed.catch-up-cron=-"})
class BankLedgerIntegrationTest {

    static final String SECRET = "bank-ledger-test-secret";
    static final String ACCOUNT = "0071005550123";
    private static final String WEBHOOK = "/api/v1/bank-transactions/webhooks/sepay";
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter SEPAY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Duration ASYNC = Duration.ofSeconds(15);
    private static final AtomicLong ORDER_NUMBERS =
            new AtomicLong(4_100_000 + ThreadLocalRandom.current().nextInt(50_000) * 10L);
    private static final AtomicLong SEPAY_IDS = new AtomicLong(700_000_000L + ThreadLocalRandom.current()
            .nextInt(50_000_000));
    private static final WireMockServer SEPAY = new WireMockServer(options().dynamicPort());

    static {
        SEPAY.start();
    }

    @DynamicPropertySource
    static void sepay(DynamicPropertyRegistry registry) {
        registry.add("stockflow.payment.bank-feed.api.base-url", () -> SEPAY.baseUrl() + "/v2");
    }

    @AfterAll
    static void stopSepay() {
        SEPAY.stop();
    }

    @Autowired MockMvc mvc;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired OrderRepository orderRepository;
    @Autowired PaymentReceiptService receipts;
    @Autowired RefundService refunds;
    @Autowired BankTransactionService bankTransactions;
    @Autowired FinanceFigures figures;
    @Autowired PaymentQueues queues;
    @Autowired com.stockflow.payment.internal.service.BankEvidenceService evidence;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean JavaMailSenderImpl mail;
    @MockitoBean JwtDecoder decoder;

    private CurrentUser sales;
    private UUID accountant;
    private UUID customerId;
    private CustomerSkuRows.Issued sku;
    private LocalDate today;

    private record Signed(UUID orderId, String contractNumber, List<UUID> installmentIds) {
    }

    @BeforeEach
    void setUp() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, full_name, email, tax_code, status, version, created_at)
                    VALUES (?, 'Cong ty So Cai', ?, ?, 'ACTIVE', 0, NOW())""", customerId,
                    "ledger-" + customerId + "@example.com", "05" + (10_000_000 + ThreadLocalRandom.current()
                            .nextInt(89_999_999)));
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '45 Hai Ba Trung, TP HCM', 'Pham Van G', 'Director', 0, NOW())""",
                    Identifiers.newId(), customerId);
            // What an earlier test of this class kept: the figures of each test are its own.
            jdbc.update("DELETE FROM payment.bank_transaction WHERE account_number = ?", ACCOUNT);
            jdbc.update("DELETE FROM payment.bank_opening_balance WHERE account_number = ?", ACCOUNT);
        });
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 50, "STANDARD", true);
        today = LocalDate.now(VIETNAM);
        SEPAY.resetAll();
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    /** A new order signed today: 30% on signing (660,000), the rest before delivery. */
    private Signed signed() {
        UUID orderId = tx.execute(s -> {
            OrderLine line = Order.line(Identifiers.newId(), new Sku(sku.sku()), 1000, Money.vnd(2_000), null)
                    .withCartons(sku.uomConversionId(), 20, 50).withTax(BigDecimal.TEN);
            return orderRepository.save(Order.draft(OrderNumber.of(today, ORDER_NUMBERS.incrementAndGet()), customerId,
                    Identifiers.newId(), List.of(line), Instant.now())).id().value();
        });
        UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
        List<SalesContracts.Installment> plan = List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 3, null),
                new SalesContracts.Installment("Rest", "BEFORE_DELIVERY", null, new BigDecimal("70"), null, null));
        SalesContracts.ContractView drafted = WithCurrentUser.call(sales, DataScope.ALL, () -> contracts.create(sales,
                orderId, new SalesContracts.Draft(null, List.of(new SalesContracts.Batch(today.plusDays(21),
                        today.plusDays(23), List.of(new SalesContracts.BatchLine(line, 20)))), plan)));
        SalesContracts.ContractView sent = WithCurrentUser.call(sales, DataScope.ALL,
                () -> contracts.send(sales, orderId, drafted.version()));
        byte[] scan = TestPdfs.blank();
        SalesContracts.ContractView signedView = WithCurrentUser.call(sales, DataScope.ALL, () -> contracts.sign(sales,
                orderId, sent.version(), IncomingFiles.sent(List.of(new FileUpload("signed.pdf", "application/pdf",
                        scan.length, new ByteArrayInputStream(scan)))), today));
        List<UUID> ids = jdbc.queryForList("SELECT id FROM payment.installment WHERE order_id = ? ORDER BY seq",
                UUID.class, orderId);
        return new Signed(orderId, signedView.contractNumber(), ids);
    }

    /** A cancelled order with 660,000 collected on it: that much to refund. */
    private UUID refundableOrder() {
        Signed order = signed();
        receipts.record(new PaymentReceiptService.RecordReceiptCommand(customerId, reference(), today, null,
                List.of(new PaymentReceipt.Payment(order.installmentIds().getFirst(), new BigDecimal("660000"))),
                accountant));
        Await.until("confirmed", ASYNC, () -> orders.findById(order.orderId()).orElseThrow().status()
                == OrderStatus.CONFIRMED);
        WithCurrentUser.run(sales, DataScope.ALL, () -> orders.cancel(order.orderId(), new CancelOrderCommand(
                CancellationReasonCode.CUSTOMER_REQUEST, "agreed with the customer", null, sales.userId())));
        return order.orderId();
    }

    private void recordRefund(UUID orderId, long amount, String reference) {
        refunds.record(new RefundService.RecordRefundCommand(orderId, BigDecimal.valueOf(amount), today, reference,
                null, accountant));
    }

    private UUID refundRecordId(String reference) {
        return jdbc.queryForObject("SELECT id FROM payment.refund_record WHERE reference = ? AND status = 'RECORDED'",
                UUID.class, reference);
    }

    private static String reference() {
        return "FT" + UUID.randomUUID().toString().replace("-", "").substring(0, 14).toUpperCase();
    }

    /** SePay's webhook body for one transfer, as its documentation gives it; the day and time are Vietnam time. */
    private static String body(long id, String direction, String when, String account, long amount, String content,
                               String reference, Long accumulated) {
        return """
                {"id":%d,"gateway":"Vietcombank","transactionDate":"%s","accountNumber":"%s","subAccount":"",
                 "code":null,"content":"%s","transferType":"%s","description":"x","transferAmount":%d,
                 "accumulated":%s,"referenceCode":"%s"}""".formatted(id, when, account, content, direction, amount,
                accumulated == null ? "null" : accumulated.toString(), reference);
    }

    private static String sign(long timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body)
                .getBytes(StandardCharsets.UTF_8)));
    }

    private void hook(String body) throws Exception {
        long now = Instant.now().getEpochSecond();
        mvc.perform(post(WEBHOOK).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-SePay-Signature", sign(now, body)).header("X-SePay-Timestamp", String.valueOf(now)))
                .andExpect(status().isOk());
    }

    /** One transfer through the webhook; returns its bank reference. */
    private String transfer(String direction, String when, long amount, String content, Long accumulated)
            throws Exception {
        String ref = reference();
        hook(body(SEPAY_IDS.incrementAndGet(), direction, when, ACCOUNT, amount, content, ref, accumulated));
        return ref;
    }

    private Map<String, Object> row(String bankReference) {
        return jdbc.queryForMap("SELECT * FROM payment.bank_transaction WHERE bank_reference = ?", bankReference);
    }

    private ResultActions as(String role, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", TestTokens.bearer(decoder, accountant, role)));
    }

    private ResultActions asAccountant(MockHttpServletRequestBuilder request) throws Exception {
        return as(Role.ACCOUNTANT.authority(), request);
    }

    private static MockHttpServletRequestBuilder ledger(String from, String to) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/bank-ledger")
                .param("from", from).param("to", to);
    }

    private static MockHttpServletRequestBuilder getOf(String url) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url);
    }

    private String ledgerJson(String from, String to) throws Exception {
        return asAccountant(ledger(from, to)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    private static BigDecimal num(String json, String path) {
        Object value = JsonPath.read(json, path);
        return value == null ? null : new BigDecimal(value.toString());
    }

    private void enterOpening(String day, long balance, Long version) throws Exception {
        asAccountant(put("/api/v1/bank-ledger/openings/" + day).contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":%d,\"note\":\"Bank statement\",\"version\":%s}".formatted(balance, version)))
                .andExpect(status().isOk());
    }

    // ---- L1: outgoing transfers and refunds -------------------------------------------------------------------------

    @Test
    @DisplayName("L1: a refund recorded BEFORE the transfer arrives: the transfer is matched on arrival, by reference and "
            + "amount, spelled as BR-03 compares references")
    void refundBeforeTheTransfer() throws Exception {
        UUID order = refundableOrder();
        String ref = reference();
        recordRefund(order, 200_000, ref);
        UUID refund = refundRecordId(ref);

        // The bank prints it in lower case with spaces: the same statement line.
        String spelled = ref.toLowerCase().substring(0, 4) + " " + ref.toLowerCase().substring(4);
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-10 09:00:00", ACCOUNT, 200_000, "hoan tien khach",
                spelled, 4_800_000L));

        Map<String, Object> kept = row(spelled);
        assertThat(kept.get("direction")).isEqualTo("OUT");
        assertThat(kept.get("status")).isEqualTo("APPLIED");
        assertThat(kept.get("refund_record_id")).isEqualTo(refund);
        assertThat(kept.get("receipt_id")).as("never a receipt").isNull();
        assertThat(kept.get("review_reason")).isNull();
        assertThat(new BigDecimal(kept.get("balance_after").toString())).isEqualByComparingTo("4800000");
    }

    @Test
    @DisplayName("K2/K10: money out matched to a refund is no receipt's evidence: no receipt, no installment, out of "
            + "the money-in total and never one of the customer's own transfers")
    void refundMatchedOutgoingIsNoReceiptEvidence() throws Exception {
        UUID order = refundableOrder();
        String ref = reference();
        recordRefund(order, 70_000, ref);
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-10 10:00:00", ACCOUNT, 70_000, "hoan tien", ref, null));
        Map<String, Object> kept = row(ref);
        assertThat(kept.get("status")).isEqualTo("APPLIED");
        assertThat(kept.get("receipt_id")).isNull();
        UUID id = (UUID) kept.get("id");

        asAccountant(getOf("/api/v1/bank-transactions/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.direction").value("OUT"))
                .andExpect(jsonPath("$.data.receiptNumber").doesNotExist())
                .andExpect(jsonPath("$.data.matchedInstallments").isEmpty())
                .andExpect(jsonPath("$.data.raw").exists());

        // The total takes the list's direction: IN by default, so "money in" leaves the refund paid out.
        String day = "2026-03-10";
        asAccountant(getOf("/api/v1/bank-transactions/summary").param("from", day).param("to", day))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.count").value(0));
        asAccountant(getOf("/api/v1/bank-transactions/summary").param("from", day).param("to", day)
                .param("direction", "OUT")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(1)).andExpect(jsonPath("$.data.totalAmount").value(70000));
        asAccountant(getOf("/api/v1/bank-transactions/summary").param("from", day).param("to", day)
                .param("direction", "ALL")).andExpect(status().isOk()).andExpect(jsonPath("$.data.count").value(1));
        asAccountant(getOf("/api/v1/bank-transactions/summary").param("direction", "SIDEWAYS"))
                .andExpect(status().isBadRequest());

        // The customer's own transfers (K10) are money in recorded as their receipt: the refund is never one.
        assertThat(evidence.mine(customerId, null, null, 0, 200).items())
                .extracting(com.stockflow.payment.internal.domain.BankEvidence.CustomerTransfer::id)
                .doesNotContain(id);
    }

    @Test
    @DisplayName("L1: a refund recorded AFTER the transfer arrived: the transfer waits (NO_REFUND_MATCHED), the record "
            + "matches it, in the same transaction")
    void refundAfterTheTransfer() throws Exception {
        UUID order = refundableOrder();
        String ref = reference();
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-11 09:00:00", ACCOUNT, 150_000, "hoan tien", ref, null));
        assertThat(row(ref)).containsEntry("status", "NEEDS_REVIEW").containsEntry("review_reason", "NO_REFUND_MATCHED");

        recordRefund(order, 150_000, ref.toLowerCase());

        Map<String, Object> matched = row(ref);
        assertThat(matched.get("status")).isEqualTo("APPLIED");
        assertThat(matched.get("refund_record_id")).isEqualTo(refundRecordId(ref.toLowerCase()));
        assertThat(matched.get("review_reason")).isNull();
    }

    @Test
    @DisplayName("L1: another amount or another reference never matches; one refund is matched to one transfer only")
    void noFuzzyMatching() throws Exception {
        UUID order = refundableOrder();
        String ref = reference();
        recordRefund(order, 100_000, ref);

        String wrongAmount = transfer("out", "2026-03-12 09:00:00", 100_001, "hoan tien " + ref, null);
        String wrongReference = reference();
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-12 09:05:00", ACCOUNT, 100_000, "hoan tien " + ref,
                wrongReference, null));
        assertThat(row(wrongAmount).get("status")).as("same reference? no: the content is never read")
                .isEqualTo("NEEDS_REVIEW");
        assertThat(row(wrongReference).get("status")).isEqualTo("NEEDS_REVIEW");

        // The right one, then the same money reported again under a new SePay id and the same reference: a repeat.
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-12 09:10:00", ACCOUNT, 100_000, "x", ref, null));
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-12 09:10:00", ACCOUNT, 100_000, "x", ref, null));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.bank_transaction WHERE bank_reference = ?",
                Long.class, ref)).as("kept once, by its reference").isEqualTo(1);
        assertThat(row(ref).get("status")).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.bank_transaction WHERE refund_record_id = ?",
                Long.class, refundRecordId(ref))).isEqualTo(1);
    }

    @Test
    @DisplayName("L1: the refund voided: the transfer goes back to 'not matched'; recorded again, it matches again")
    void voidReleasesTheTransfer() throws Exception {
        UUID order = refundableOrder();
        String ref = reference();
        recordRefund(order, 120_000, ref);
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-13 09:00:00", ACCOUNT, 120_000, "x", ref, null));
        assertThat(row(ref).get("status")).isEqualTo("APPLIED");

        refunds.voidRecord(refundRecordId(ref), "recorded against the wrong order", accountant);

        Map<String, Object> released = row(ref);
        assertThat(released.get("status")).isEqualTo("NEEDS_REVIEW");
        assertThat(released.get("review_reason")).isEqualTo("NO_REFUND_MATCHED");
        assertThat(released.get("refund_record_id")).isNull();

        recordRefund(order, 120_000, ref);
        assertThat(row(ref).get("status")).as("the right refund, recorded again").isEqualTo("APPLIED");
        assertThat(row(ref).get("refund_record_id")).isEqualTo(refundRecordId(ref));
    }

    @Test
    @DisplayName("L1: the nightly catch-up tries the transfers still waiting for a refund again, and reads money out of "
            + "SePay's list too")
    void catchUpMatchesAndReadsOutgoing() throws Exception {
        UUID order = refundableOrder();
        String waiting = reference();
        recordRefund(order, 90_000, waiting);
        // A transfer that was kept as "no refund" while its refund was being recorded (the race the sweep closes).
        tx.executeWithoutResult(t -> jdbc.update("""
                INSERT INTO payment.bank_transaction (id, provider, provider_transaction_id, source, dedupe_key,
                    direction, account_number, amount, content, bank_reference, transaction_at, received_at, raw,
                    status, review_reason, review_note, decided_at, version, created_at)
                VALUES (?, 'SEPAY', ?, 'WEBHOOK', ?, 'OUT', ?, 90000, 'x', ?, '2026-03-14 02:00:00+00',
                    '2026-03-14 02:00:00+00', '{}'::jsonb, 'NEEDS_REVIEW', 'NO_REFUND_MATCHED', 'none yet',
                    '2026-03-14 02:00:00+00', 0, NOW())""", Identifiers.newId(),
                String.valueOf(SEPAY_IDS.incrementAndGet()), "OUT:REF:" + waiting, ACCOUNT, waiting));

        String listed = reference();
        String viaApi = Instant.parse("2026-03-14T03:00:00Z").atZone(VIETNAM).toOffsetDateTime().toString();
        SEPAY.stubFor(get(urlPathEqualTo("/v2/transactions")).withQueryParam("transfer_type", equalTo("in"))
                .willReturn(okJson("{\"status\":\"success\",\"data\":[],\"meta\":{\"pagination\":{\"has_more\":false}}}")));
        SEPAY.stubFor(get(urlPathEqualTo("/v2/transactions")).withQueryParam("transfer_type", equalTo("out"))
                .willReturn(okJson("""
                        {"status":"success","data":[
                          {"id":"%s","transaction_date":"%s","account_number":"%s","transfer_type":"out","amount_in":0,
                           "amount_out":40000,"accumulated":"7160000","transaction_content":"phi","reference_number":"%s",
                           "code":null}],
                         "meta":{"pagination":{"has_more":false}}}""".formatted(UUID.randomUUID(), viaApi, ACCOUNT,
                        listed))));

        BankTransactionService.CatchUp run = bankTransactions.catchUp();

        assertThat(run.read()).isEqualTo(1);
        assertThat(run.kept()).isEqualTo(1);
        assertThat(run.listRead()).isTrue();
        assertThat(row(waiting)).containsEntry("status", "APPLIED");
        assertThat(row(waiting).get("refund_record_id")).isEqualTo(refundRecordId(waiting));
        Map<String, Object> read = row(listed);
        assertThat(read).containsEntry("direction", "OUT").containsEntry("source", "CATCH_UP")
                .containsEntry("status", "NEEDS_REVIEW").containsEntry("review_reason", "NO_REFUND_MATCHED");
        assertThat(new BigDecimal(read.get("amount").toString())).isEqualByComparingTo("40000");
        assertThat(new BigDecimal(read.get("balance_after").toString())).isEqualByComparingTo("7160000");
    }

    // ---- L2: outgoing never enters the incoming readings ------------------------------------------------------------

    @Test
    @DisplayName("L2: money out never enters the incoming list, the review queue, the unmatched figure or an assignment; "
            + "direction OUT / ALL list it; the Accountant may ignore it")
    void outgoingStaysOutOfTheIncomingReadings() throws Exception {
        long unmatchedBefore = figures.unmatchedTransfers().count();
        long queueBefore = queues.transfersToReview(50).totalElements();

        String out = transfer("out", "2026-03-15 09:00:00", 55_000, "phi dich vu", null);
        UUID id = (UUID) row(out).get("id");
        String in = transfer("in", "2026-03-15 09:05:00", 77_000, "thanh toan tien hang", null);
        UUID inId = (UUID) row(in).get("id");

        assertThat(figures.unmatchedTransfers().count()).as("only the incoming one").isEqualTo(unmatchedBefore + 1);
        assertThat(queues.transfersToReview(50).totalElements()).isEqualTo(queueBefore + 1);

        String incoming = asAccountant(getOf("/api/v1/bank-transactions").param("size", "200"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(ids(incoming)).contains(inId.toString()).doesNotContain(id.toString());
        String review = asAccountant(getOf("/api/v1/bank-transactions").param("status", "NEEDS_REVIEW")
                .param("size", "200")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(ids(review)).contains(inId.toString()).doesNotContain(id.toString());
        String outgoing = asAccountant(getOf("/api/v1/bank-transactions").param("direction", "OUT")
                .param("size", "200")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(ids(outgoing)).contains(id.toString()).doesNotContain(inId.toString());
        String all = asAccountant(getOf("/api/v1/bank-transactions").param("direction", "ALL").param("size", "200"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(ids(all)).contains(id.toString(), inId.toString());
        asAccountant(getOf("/api/v1/bank-transactions").param("direction", "SIDEWAYS"))
                .andExpect(status().isBadRequest());

        asAccountant(getOf("/api/v1/bank-transactions/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.direction").value("OUT"))
                .andExpect(jsonPath("$.data.status").value("NEEDS_REVIEW"))
                .andExpect(jsonPath("$.data.reviewReason").value("NO_REFUND_MATCHED"))
                .andExpect(jsonPath("$.data.refundRecordId").doesNotExist())
                .andExpect(jsonPath("$.data.raw").exists());

        Signed signed = signed();
        asAccountant(post("/api/v1/bank-transactions/{id}/assignment", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerId\":\"%s\",\"lines\":[{\"installmentId\":\"%s\",\"amount\":55000}]}"
                        .formatted(customerId, signed.installmentIds().getFirst())))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("BANK_TRANSACTION_OUTGOING"));

        asAccountant(post("/api/v1/bank-transactions/{id}/ignore", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"Bank fee, not a refund\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("IGNORED"));
    }

    private static List<String> ids(String page) {
        return JsonPath.read(page, "$.data.items[*].id");
    }

    @Test
    @DisplayName("the webhook keeps money out once by its reference - and never takes it for an incoming transfer with "
            + "the same reference")
    void webhookDedupe() throws Exception {
        String ref = reference();
        long id = SEPAY_IDS.incrementAndGet();
        String out = body(id, "out", "2026-03-16 09:00:00", ACCOUNT, 10_000, "x", ref, 1_000_000L);
        hook(out);
        hook(out);
        hook(body(SEPAY_IDS.incrementAndGet(), "out", "2026-03-16 09:00:00", ACCOUNT, 10_000, "x", ref, 1_000_000L));
        hook(body(SEPAY_IDS.incrementAndGet(), "in", "2026-03-16 09:01:00", ACCOUNT, 10_000, "x", ref, 1_010_000L));

        assertThat(jdbc.queryForList("SELECT direction FROM payment.bank_transaction WHERE bank_reference = ? "
                + "ORDER BY direction", String.class, ref)).containsExactly("IN", "OUT");
    }

    // ---- L3: opening balance ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("L3: one entry per day; typing it again replaces figure, note, who and when; a stale version is 409; the "
            + "day cannot be in the future; the history is newest first")
    void openingBalance() throws Exception {
        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-01").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":1204500000,\"note\":\"Bank statement\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.balanceOn").value("2026-04-01"))
                .andExpect(jsonPath("$.data.balance").value(1204500000))
                .andExpect(jsonPath("$.data.note").value("Bank statement"))
                .andExpect(jsonPath("$.data.enteredBy").value(accountant.toString()))
                .andExpect(jsonPath("$.data.version").value(0));

        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-01").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":1204500500,\"version\":0}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.balance").value(1204500500))
                .andExpect(jsonPath("$.data.note").doesNotExist()).andExpect(jsonPath("$.data.version").value(1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.bank_opening_balance WHERE account_number = ?",
                Long.class, ACCOUNT)).as("replaced, not added").isEqualTo(1);

        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-01").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":1,\"version\":0}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-01").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":1}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-02").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":1,\"version\":3}")).andExpect(status().isConflict());

        asAccountant(put("/api/v1/bank-ledger/openings/" + today.plusDays(1)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":1}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-03").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":10.5}")).andExpect(status().isBadRequest());
        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-03").contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"no balance\"}")).andExpect(status().isBadRequest());
        asAccountant(put("/api/v1/bank-ledger/openings/2026-04-03").contentType(MediaType.APPLICATION_JSON)
                .content("{\"balance\":-2500000,\"note\":\"Overdraft\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.balance").value(-2500000));

        asAccountant(getOf("/api/v1/bank-ledger/openings")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].balanceOn").value("2026-04-03"))
                .andExpect(jsonPath("$.data[1].balanceOn").value("2026-04-01"))
                .andExpect(jsonPath("$.data[1].balance").value(1204500500))
                .andExpect(jsonPath("$.data[1].enteredBy").value(accountant.toString()));
    }

    // ---- L3 + L4: the ledger ----------------------------------------------------------------------------------------

    /**
     * Opening 10,000,000 typed for day D (the first of four days). D: 660,000 in, matched to a receipt (the order's
     * installment); 1,000,000 in, waiting. D+1: 300,000 out, a refund recorded for it; 50,000 out, no refund. D+2, one
     * second before midnight: 200,000 in, ignored. D+3 at midnight: 1,000 in. SePay's balances are the true running ones.
     * Each test seeds days of its own, so the receipts of an earlier test never fall in its period.
     */
    private record Seeded(String matchedRef, String refundRef, String waitingOut, String ignoredRef,
                          Signed order, UUID refundOrder) {
    }

    private static String day(LocalDate base, int plus) {
        return base.plusDays(plus).toString();
    }

    private Seeded seedLedger(LocalDate d) throws Exception {
        Signed order = signed();
        UUID refundOrder = refundableOrder();
        String refundRef = reference();
        recordRefund(refundOrder, 300_000, refundRef);
        String matched = reference();
        hook(body(SEPAY_IDS.incrementAndGet(), "in", day(d, 0) + " 09:00:00", ACCOUNT, 660_000,
                order.contractNumber() + " DOT1", matched, 10_660_000L));
        transfer("in", day(d, 0) + " 10:00:00", 1_000_000, "thanh toan tien hang", 11_660_000L);
        hook(body(SEPAY_IDS.incrementAndGet(), "out", day(d, 1) + " 11:00:00", ACCOUNT, 300_000, "hoan tien", refundRef,
                11_360_000L));
        String waitingOut = transfer("out", day(d, 1) + " 12:00:00", 50_000, "phi dich vu", 11_310_000L);
        String ignored = transfer("in", day(d, 2) + " 23:59:59", 200_000, "lai tien gui", 11_510_000L);
        asAccountant(post("/api/v1/bank-transactions/{id}/ignore", row(ignored).get("id"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Interest paid by the bank\"}"))
                .andExpect(status().isOk());
        transfer("in", day(d, 3) + " 00:00:00", 1_000, "chuyen khoan", 11_511_000L);
        enterOpening(day(d, 0), 10_000_000, null);
        return new Seeded(matched, refundRef, waitingOut, ignored, order, refundOrder);
    }

    @Test
    @DisplayName("L3, L4: the numbers of a period over transactions of known sums: opening, in, out, closing, by match, "
            + "running balance, the four checks - and the day boundaries are Vietnam's")
    void ledgerNumbersAreExact() throws Exception {
        LocalDate d = LocalDate.of(2026, 3, 2);
        Seeded seeded = seedLedger(d);
        // A receipt recorded by hand in the period, with no transfer behind it.
        receipts.record(new PaymentReceiptService.RecordReceiptCommand(customerId, reference(),
                d.plusDays(1), null, List.of(new PaymentReceipt.Payment(
                        signed().installmentIds().getFirst(), new BigDecimal("100000"))), accountant));

        String json = ledgerJson(day(d, 0), day(d, 2));

        assertThat(JsonPath.<String>read(json, "$.data.account.accountNumber")).isEqualTo(ACCOUNT);
        assertThat(JsonPath.<String>read(json, "$.data.account.bankName")).isEqualTo("Vietcombank");
        assertThat(JsonPath.<String>read(json, "$.data.opening.source")).isEqualTo("ENTERED");
        assertThat(JsonPath.<String>read(json, "$.data.opening.enteredOn")).isEqualTo(day(d, 0));
        assertThat(JsonPath.<String>read(json, "$.data.opening.enteredBy")).isEqualTo(accountant.toString());
        assertThat(num(json, "$.data.opening.balance")).isEqualByComparingTo("10000000");
        assertThat(num(json, "$.data.in.amount")).isEqualByComparingTo("1860000");
        assertThat(num(json, "$.data.in.count")).isEqualByComparingTo("3");
        assertThat(num(json, "$.data.out.amount")).isEqualByComparingTo("350000");
        assertThat(num(json, "$.data.out.count")).isEqualByComparingTo("2");
        assertThat(num(json, "$.data.closing")).isEqualByComparingTo("11510000");
        assertThat(num(json, "$.data.byMatch.matched.amount")).isEqualByComparingTo("660000");
        assertThat(num(json, "$.data.byMatch.unmatched.amount")).as("1,000,000 in + 50,000 out")
                .isEqualByComparingTo("1050000");
        assertThat(num(json, "$.data.byMatch.unmatched.count")).isEqualByComparingTo("2");
        assertThat(num(json, "$.data.byMatch.ignored.amount")).isEqualByComparingTo("200000");
        assertThat(num(json, "$.data.byMatch.refundMatched.amount")).isEqualByComparingTo("300000");

        // The rows, newest first, each with the balance after it.
        assertThat(JsonPath.<List<Object>>read(json, "$.data.rows")).hasSize(5);
        assertThat(JsonPath.<List<String>>read(json, "$.data.rows[*].match"))
                .containsExactly("IGNORED", "UNMATCHED", "REFUND_MATCHED", "UNMATCHED", "MATCHED");
        assertThat(JsonPath.<List<String>>read(json, "$.data.rows[*].direction"))
                .containsExactly("IN", "OUT", "OUT", "IN", "IN");
        assertThat(JsonPath.<List<Number>>read(json, "$.data.rows[*].balance").stream()
                .map(n -> new BigDecimal(n.toString())).toList()).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("11510000"), new BigDecimal("11310000"), new BigDecimal("11360000"),
                        new BigDecimal("11660000"), new BigDecimal("10660000"));
        assertThat(JsonPath.<List<Number>>read(json, "$.data.rows[*].sepayBalance").stream()
                .map(n -> new BigDecimal(n.toString())).toList()).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("11510000"), new BigDecimal("11310000"), new BigDecimal("11360000"),
                        new BigDecimal("11660000"), new BigDecimal("10660000"));
        // The matched incoming row names its receipt, order and customer; the refund row its refund record.
        assertThat(JsonPath.<String>read(json, "$.data.rows[4].bankReference")).isEqualTo(seeded.matchedRef());
        assertThat(JsonPath.<String>read(json, "$.data.rows[4].receiptReference")).isEqualTo(seeded.matchedRef());
        assertThat(JsonPath.<String>read(json, "$.data.rows[4].customerName")).isEqualTo("Cong ty So Cai");
        assertThat(JsonPath.<String>read(json, "$.data.rows[4].orderNumber")).isEqualTo(jdbc.queryForObject(
                "SELECT order_number FROM payment.installment WHERE id = ?", String.class,
                seeded.order().installmentIds().getFirst()));
        assertThat(JsonPath.<String>read(json, "$.data.rows[4].gateway")).isEqualTo("Vietcombank");
        assertThat(JsonPath.<String>read(json, "$.data.rows[2].refundRecordId"))
                .isEqualTo(refundRecordId(seeded.refundRef()).toString());
        assertThat(JsonPath.<String>read(json, "$.data.rows[2].refundReference")).isEqualTo(seeded.refundRef());
        assertThat(JsonPath.<String>read(json, "$.data.rows[2].customerName")).isEqualTo("Cong ty So Cai");

        // The four checks, with their numbers.
        assertThat(JsonPath.<Boolean>read(json, "$.data.checks.balanceMoves.ok")).isTrue();
        assertThat(num(json, "$.data.checks.balanceMoves.opening")).isEqualByComparingTo("10000000");
        assertThat(num(json, "$.data.checks.balanceMoves.in")).isEqualByComparingTo("1860000");
        assertThat(num(json, "$.data.checks.balanceMoves.out")).isEqualByComparingTo("350000");
        assertThat(num(json, "$.data.checks.balanceMoves.closing")).isEqualByComparingTo("11510000");
        assertThat(JsonPath.<Boolean>read(json, "$.data.checks.sepayBalance.ok")).isTrue();
        assertThat(num(json, "$.data.checks.sepayBalance.sepay")).isEqualByComparingTo("11510000");
        assertThat(JsonPath.<Boolean>read(json, "$.data.checks.inByMatch.ok")).isTrue();
        assertThat(num(json, "$.data.checks.inByMatch.matched")).isEqualByComparingTo("660000");
        assertThat(num(json, "$.data.checks.inByMatch.unmatched")).as("only what came in").isEqualByComparingTo("1000000");
        assertThat(num(json, "$.data.checks.inByMatch.ignored")).isEqualByComparingTo("200000");
        assertThat(num(json, "$.data.checks.manualReceipts.count")).isEqualByComparingTo("1");
        assertThat(num(json, "$.data.checks.manualReceipts.amount")).isEqualByComparingTo("100000");

        // 5 March, from midnight: derived from the typed day, one dong-thousand moved in on the very first instant.
        String next = ledgerJson(day(d, 3), day(d, 3));
        assertThat(JsonPath.<String>read(next, "$.data.opening.source")).isEqualTo("DERIVED");
        assertThat(JsonPath.<String>read(next, "$.data.opening.enteredOn")).isEqualTo(day(d, 0));
        assertThat(num(next, "$.data.opening.balance")).isEqualByComparingTo("11510000");
        assertThat(num(next, "$.data.opening.sepayBalance")).as("SePay's balance after the last one before")
                .isEqualByComparingTo("11510000");
        assertThat(num(next, "$.data.in.amount")).isEqualByComparingTo("1000");
        assertThat(num(next, "$.data.closing")).isEqualByComparingTo("11511000");
        assertThat(JsonPath.<Boolean>read(next, "$.data.checks.sepayBalance.ok")).isTrue();

        // From the third: the typed day was the second, so the opening moves forward by what happened on it.
        String third = ledgerJson(day(d, 1), day(d, 1));
        assertThat(JsonPath.<String>read(third, "$.data.opening.source")).isEqualTo("DERIVED");
        assertThat(num(third, "$.data.opening.balance")).isEqualByComparingTo("11660000");
        assertThat(num(third, "$.data.closing")).isEqualByComparingTo("11310000");
        assertThat(num(third, "$.data.checks.manualReceipts.count")).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("L3: no balance typed on or before the first day: no opening, no closing, no running balance - the rows "
            + "are still listed and the checks that need a balance say so")
    void noOpeningBalance() throws Exception {
        LocalDate d = LocalDate.of(2026, 7, 2);
        seedLedger(d);

        String json = ledgerJson(day(d, -1), day(d, 2));

        assertThat(JsonPath.<Object>read(json, "$.data.opening")).isNull();
        assertThat(JsonPath.<Object>read(json, "$.data.closing")).isNull();
        assertThat(JsonPath.<List<Object>>read(json, "$.data.rows")).hasSize(5);
        assertThat(JsonPath.<List<Object>>read(json, "$.data.rows[*].balance")).containsOnlyNulls();
        assertThat(num(json, "$.data.in.amount")).isEqualByComparingTo("1860000");
        assertThat(JsonPath.<Object>read(json, "$.data.checks.balanceMoves.ok")).isNull();
        assertThat(JsonPath.<Object>read(json, "$.data.checks.sepayBalance.ok")).isNull();
        assertThat(num(json, "$.data.checks.sepayBalance.sepay")).isEqualByComparingTo("11510000");
        assertThat(JsonPath.<Boolean>read(json, "$.data.checks.inByMatch.ok")).isTrue();
    }

    @Test
    @DisplayName("L4 (2): a closing balance that is not SePay's is not ok, and both numbers are shown")
    void sepayDisagrees() throws Exception {
        LocalDate d = LocalDate.of(2026, 8, 2);
        seedLedger(d);
        enterOpening(day(d, 0), 10_000_001, 0L);

        String json = ledgerJson(day(d, 0), day(d, 2));

        assertThat(JsonPath.<Boolean>read(json, "$.data.checks.balanceMoves.ok")).as("the arithmetic is right").isTrue();
        assertThat(JsonPath.<Boolean>read(json, "$.data.checks.sepayBalance.ok")).isFalse();
        assertThat(num(json, "$.data.checks.sepayBalance.closing")).isEqualByComparingTo("11510001");
        assertThat(num(json, "$.data.checks.sepayBalance.sepay")).isEqualByComparingTo("11510000");
    }

    @Test
    @DisplayName("L4 (4): the receipts recorded by hand, their list and the check's count and sum are one predicate")
    void manualReceipts() throws Exception {
        Signed order = signed();
        UUID first = receipts.record(new PaymentReceiptService.RecordReceiptCommand(customerId, reference(),
                LocalDate.of(2026, 5, 6), "Cash handed over", List.of(new PaymentReceipt.Payment(
                        order.installmentIds().getFirst(), new BigDecimal("400000"))), accountant)).receipt().id();
        UUID second = receipts.record(new PaymentReceiptService.RecordReceiptCommand(customerId, reference(),
                LocalDate.of(2026, 5, 7), null, List.of(new PaymentReceipt.Payment(
                        order.installmentIds().getFirst(), new BigDecimal("260000"))), accountant)).receipt().id();
        UUID outside = receipts.record(new PaymentReceiptService.RecordReceiptCommand(customerId, reference(),
                LocalDate.of(2026, 5, 8), null, List.of(new PaymentReceipt.Payment(
                        signed().installmentIds().getFirst(), new BigDecimal("1000"))), accountant)).receipt().id();

        String json = ledgerJson("2026-05-06", "2026-05-07");
        assertThat(num(json, "$.data.checks.manualReceipts.count")).isEqualByComparingTo("2");
        assertThat(num(json, "$.data.checks.manualReceipts.amount")).isEqualByComparingTo("660000");

        String list = asAccountant(getOf("/api/v1/bank-ledger/manual-receipts").param("from", "2026-05-06")
                .param("to", "2026-05-07").param("size", "1")).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        assertThat(num(list, "$.data.totalElements")).isEqualByComparingTo("2");
        assertThat(JsonPath.<List<Object>>read(list, "$.data.items")).hasSize(1);
        assertThat(JsonPath.<String>read(list, "$.data.items[0].receiptId")).as("latest received first")
                .isEqualTo(second.toString());
        assertThat(JsonPath.<String>read(list, "$.data.items[0].customerName")).isEqualTo("Cong ty So Cai");
        String all = asAccountant(getOf("/api/v1/bank-ledger/manual-receipts").param("from", "2026-05-06")
                .param("to", "2026-05-07")).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<String>>read(all, "$.data.items[*].receiptId"))
                .containsExactly(second.toString(), first.toString()).doesNotContain(outside.toString());
    }

    @Test
    @DisplayName("a period is at most 366 days, from before to, both given; more than 5,000 transactions is refused")
    void periodAndSizeLimits() throws Exception {
        asAccountant(ledger("2026-01-01", "2027-01-02")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        asAccountant(ledger("2026-01-01", "2027-01-01")).andExpect(status().isOk());
        asAccountant(ledger("2026-03-05", "2026-03-04")).andExpect(status().isBadRequest());
        asAccountant(getOf("/api/v1/bank-ledger").param("from", "2026-03-05")).andExpect(status().isBadRequest());
        asAccountant(getOf("/api/v1/bank-ledger/export").param("from", "2026-03-05")).andExpect(status().isBadRequest());

        tx.executeWithoutResult(t -> jdbc.update("""
                INSERT INTO payment.bank_transaction (id, provider, provider_transaction_id, source, dedupe_key,
                    direction, account_number, amount, transaction_at, received_at, raw, status, version, created_at)
                SELECT gen_random_uuid(), 'SEPAY', 'bulk-' || g, 'WEBHOOK', 'bulk-' || g, 'IN', ?, 1000,
                       TIMESTAMPTZ '2026-06-10 00:00:00+07' + g * interval '10 seconds', NOW(), '{}'::jsonb,
                       'RECEIVED', 0, NOW()
                  FROM generate_series(1, 5001) g""", ACCOUNT));
        asAccountant(ledger("2026-06-10", "2026-06-10")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"));
        tx.executeWithoutResult(t -> jdbc.update("DELETE FROM payment.bank_transaction WHERE provider_transaction_id = "
                + "'bulk-5001'"));
        String ok = ledgerJson("2026-06-10", "2026-06-10");
        assertThat(JsonPath.<List<Object>>read(ok, "$.data.rows")).hasSize(5000);
    }

    // ---- export -----------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("the export is an XLSX of the same rows, oldest first, between the opening and the closing balance; money "
            + "is a number; it is audited")
    void exportsTheLedger() throws Exception {
        LocalDate d = LocalDate.of(2026, 9, 2);
        seedLedger(d);
        long audited = jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE action = 'EXPORT' "
                + "AND resource_type = 'bank-ledger'", Long.class);

        byte[] file = asAccountant(getOf("/api/v1/bank-ledger/export").param("from", day(d, 0))
                .param("to", day(d, 2))).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Content-Type", org.hamcrest.Matchers.containsString("spreadsheetml")))
                .andReturn().getResponse().getContentAsByteArray();

        assertThat(file).startsWith('P', 'K');
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            Sheet sheet = book.getSheetAt(0);
            int header = -1;
            for (int i = 0; i <= sheet.getLastRowNum(); i++) {
                Row r = sheet.getRow(i);
                if (r != null && r.getCell(0) != null && r.getCell(0).getCellType() == CellType.STRING
                        && r.getCell(5) != null && r.getCell(8) != null && r.getCell(9) != null) {
                    header = i;
                    break;
                }
            }
            assertThat(header).as("the header row").isGreaterThan(0);
            Row head = sheet.getRow(header);
            assertThat(head.getPhysicalNumberOfCells()).isEqualTo(10);
            assertThat(head.getCell(6).getStringCellValue()).isNotBlank();
            // opening, five transactions oldest first, closing
            assertThat(sheet.getLastRowNum() - header).isEqualTo(7);
            Row opening = sheet.getRow(header + 1);
            assertThat(opening.getCell(8).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(opening.getCell(8).getNumericCellValue()).isEqualTo(10_000_000d);
            Row firstTransaction = sheet.getRow(header + 2);
            assertThat(firstTransaction.getCell(6).getNumericCellValue()).as("in").isEqualTo(660_000d);
            assertThat(firstTransaction.getCell(8).getNumericCellValue()).isEqualTo(10_660_000d);
            assertThat(firstTransaction.getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            Row refund = sheet.getRow(header + 4);
            assertThat(refund.getCell(7).getNumericCellValue()).as("out").isEqualTo(300_000d);
            assertThat(refund.getCell(6)).as("no figure in the other column").satisfiesAnyOf(
                    cell -> assertThat(cell).isNull(), cell -> assertThat(cell.getCellType()).isEqualTo(CellType.BLANK));
            Row lastTransaction = sheet.getRow(header + 6);
            assertThat(lastTransaction.getCell(6).getNumericCellValue()).isEqualTo(200_000d);
            Cell closing = sheet.getRow(header + 7).getCell(8);
            assertThat(closing.getNumericCellValue()).isEqualTo(11_510_000d);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform.audit_log WHERE action = 'EXPORT' "
                + "AND resource_type = 'bank-ledger'", Long.class)).isEqualTo(audited + 1);
    }

    // ---- who may do what --------------------------------------------------------------------------------------------

    @Test
    @DisplayName("the Accountant and the System Admin read, export and type; Sales and the Warehouse Manager are refused "
            + "everything; a role that may read but not update cannot type a balance")
    void permissions() throws Exception {
        String payload = "{\"balance\":1000}";
        for (String role : List.of(Role.ACCOUNTANT.authority(), Role.SYSTEM_ADMIN.authority())) {
            as(role, ledger("2026-03-02", "2026-03-04")).andExpect(status().isOk());
            as(role, getOf("/api/v1/bank-ledger/manual-receipts").param("from", "2026-03-02")
                    .param("to", "2026-03-04")).andExpect(status().isOk());
            as(role, getOf("/api/v1/bank-ledger/openings")).andExpect(status().isOk());
            as(role, getOf("/api/v1/bank-ledger/export").param("from", "2026-03-02").param("to", "2026-03-04"))
                    .andExpect(status().isOk());
        }
        as(Role.SYSTEM_ADMIN.authority(), put("/api/v1/bank-ledger/openings/2026-02-01")
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());

        for (String role : List.of(Role.SALES_STAFF.authority(), Role.WAREHOUSE_MANAGER.authority())) {
            as(role, ledger("2026-03-02", "2026-03-04")).andExpect(status().isForbidden());
            as(role, getOf("/api/v1/bank-ledger/manual-receipts").param("from", "2026-03-02")
                    .param("to", "2026-03-04")).andExpect(status().isForbidden());
            as(role, getOf("/api/v1/bank-ledger/openings")).andExpect(status().isForbidden());
            as(role, getOf("/api/v1/bank-ledger/export").param("from", "2026-03-02").param("to", "2026-03-04"))
                    .andExpect(status().isForbidden());
            as(role, put("/api/v1/bank-ledger/openings/2026-02-02").contentType(MediaType.APPLICATION_JSON)
                    .content(payload)).andExpect(status().isForbidden());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment.bank_opening_balance WHERE account_number = ?",
                Long.class, ACCOUNT)).as("only the administrator's entry").isEqualTo(1);

        // A role made at run time (ADR-0008) with READ and nothing else.
        tx.executeWithoutResult(t -> {
            UUID role = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO identity.app_role (id, code, name, version, created_at, is_system, data_scope)
                    VALUES (?, 'LEDGER_READER', 'Ledger reader', 0, NOW(), false, 'ALL')
                    ON CONFLICT (code) DO NOTHING""", role);
            jdbc.update("""
                    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at)
                    SELECT gen_random_uuid(), r.id, p.id, 0, NOW()
                      FROM identity.app_role r, identity.permission p
                     WHERE r.code = 'LEDGER_READER' AND p.code = 'payment-bank-ledger:READ'
                    ON CONFLICT DO NOTHING""");
        });
        as("LEDGER_READER", ledger("2026-03-02", "2026-03-04")).andExpect(status().isOk());
        as("LEDGER_READER", put("/api/v1/bank-ledger/openings/2026-02-03").contentType(MediaType.APPLICATION_JSON)
                .content(payload)).andExpect(status().isForbidden());
        as("LEDGER_READER", getOf("/api/v1/bank-ledger/export").param("from", "2026-03-02").param("to", "2026-03-04"))
                .andExpect(status().isForbidden());
    }
}
