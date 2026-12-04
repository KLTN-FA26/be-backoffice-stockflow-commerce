package com.stockflow.invoicing;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.DownloadDisposition;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.invoicing.api.EInvoiceListing;
import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceStatus;
import com.stockflow.invoicing.internal.repository.EInvoiceListingAdapter;
import com.stockflow.invoicing.internal.service.EInvoiceIssuance;
import com.stockflow.invoicing.internal.service.EInvoiceQueryService;
import com.stockflow.invoicing.internal.service.FirstSend;
import com.stockflow.notification.api.EInvoiceDirectory;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.support.Await;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.ShipmentRows;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.VatOfTheDay;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role screens C-I (QUYET-DINH B5, F5) over HTTP with the real security chain, role matrix and database: Sales were
 * granted {@code einvoices:READ} by V20270130000100, and every read path holds them to the invoices of the customers
 * they act for - owned, covered today, or with no working owner (BR-S12). Another salesperson's customer's invoice is
 * 404 {@code EINVOICE_NOT_FOUND} on every path, the same answer as an id that names nothing, so its id tells them
 * nothing; the register and the provider's calls are not theirs at all. The Sales Manager and the accountant read every
 * customer's; resending an invoice e-mail moved to {@code einvoice-mails:UPDATE} (QUYET-DINH F1).
 *
 * <p>Annotated as {@code CustomerEInvoicePortalIntegrationTest} is, so the two share one application context. The
 * invoices are real: orders delivered through the order module, drafts drawn up by its listener, issued through the
 * sandbox provider. They are made once for the class - an order to a delivered shipment is slow - and each test only
 * reads them, except the reassignment, which makes its own.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.upload-inspection.enabled=false", "stockflow.notification.email.customer.enabled=false"})
class EInvoiceSalesScopeIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);
    private static final String BASE = "/api/v1/einvoices";

    @Autowired MockMvc mvc;
    @Autowired EInvoiceDirectory directory;
    @MockitoBean JwtDecoder decoder;
    /** The test profile's local store signs no browser URL; the spy answers an https one, as MinIO would. */
    @MockitoSpyBean FileStorage presigner;
    @Autowired OrderService orders;
    @Autowired EInvoiceIssuance issuance;
    @Autowired EInvoiceQueryService queries;
    @Autowired EInvoiceListing listing;
    @Autowired EInvoiceListingAdapter listingQuery;
    @Autowired ApplicationContext context;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired Clock clock;

    /**
     * The invoices every test reads, made once.
     *
     * @param sale        the salesperson under test: owns {@code owned}'s customer and covers today for the owner of
     *                    {@code covered}'s
     * @param owned       issued, of a customer {@code sale} owns
     * @param covered     a draft, of a customer whose owner {@code sale} covers for today
     * @param unowned     a draft, of a customer waiting for an owner (NEEDS_ASSIGNMENT)
     * @param foreign     issued, of a customer another working salesperson owns
     */
    private record World(UUID sale, UUID otherSale, UUID manager, UUID accountant, EInvoice.Snapshot owned,
                         EInvoice.Snapshot covered, EInvoice.Snapshot unowned, EInvoice.Snapshot foreign) {
    }

    private static World world;

    private SecuredMvc http;
    private SalesOwners people;
    private ConfirmedOrders confirmedOrders;
    private UUID staff;

    @BeforeEach
    void presignedUrls() {
        doAnswer(call -> "https://minio.test/" + call.getArgument(0) + "?X-Amz-Signature=test").when(presigner)
                .presignedDownloadUrl(anyString(), any(Duration.class), nullable(DownloadDisposition.class));
    }

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        people = new SalesOwners(context);
        confirmedOrders = new ConfirmedOrders(context);
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        if (world == null) {
            world = buildWorld();
        }
    }

    private World buildWorld() {
        UUID accountant = new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        UUID sale = people.salesperson();
        UUID otherSale = people.salesperson();
        UUID absent = people.salesperson();
        UUID manager = people.account("SALES_MANAGER");

        EInvoice.Snapshot owned = issued(customer(), accountant);
        EInvoice.Snapshot covered = draft(customer());
        EInvoice.Snapshot unowned = draft(customer());
        EInvoice.Snapshot foreign = issued(customer(), accountant);

        people.own(owned.customerId(), sale);
        people.own(covered.customerId(), absent);
        people.cover(absent, sale, today());
        write("UPDATE customer.customer SET sales_owner_state = 'NEEDS_ASSIGNMENT' WHERE id = ?",
                unowned.customerId());
        people.own(foreign.customerId(), otherSale);
        return new World(sale, otherSale, manager, accountant, owned, covered, unowned, foreign);
    }

    // ---- the list ---------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-I I-1: Sales list the invoices of the customers they own, cover today and that have no working "
            + "owner - not another salesperson's customer's, even asked for by customerId")
    void salesListOnlyTheCustomersTheyActFor() throws Exception {
        for (EInvoice.Snapshot readable : List.of(world.owned(), world.covered(), world.unowned())) {
            asSale(get(BASE).param("customerId", readable.customerId().toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.totalElements").value(1))
                    .andExpect(jsonPath("$.data.items[0].id").value(readable.id().toString()));
        }
        String answer = asSale(get(BASE).param("customerId", world.foreign().customerId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andReturn().getResponse().getContentAsString();
        assertThat(answer).doesNotContain(world.foreign().code(), world.foreign().id().toString());
        // Without a filter the foreign customer's invoice is absent too, whatever else the shared database holds.
        String all = asSale(get(BASE).param("size", "200")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(all).doesNotContain(world.foreign().id().toString());
    }

    @Test
    @DisplayName("C-I I-1 responsibleToMe: Sales see only the customers they own or cover (not the unowned ones); a "
            + "manager answers for none in particular, so it is an empty page")
    void responsibleToMeNarrowsToOwnedAndCovered() throws Exception {
        asSale(get(BASE).param("responsibleToMe", "true").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.items[*].id").value(org.hamcrest.Matchers.containsInAnyOrder(
                        world.owned().id().toString(), world.covered().id().toString())));
        http.asRole(Role.SALES_MANAGER, world.manager(), get(BASE).param("responsibleToMe", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
        http.asRole(Role.ACCOUNTANT, world.accountant(), get(BASE).param("responsibleToMe", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test
    @DisplayName("C-I: the Sales Manager and the accountant (einvoices-all-customers:READ) list and read every "
            + "customer's invoices")
    void managersAndTheAccountantReadEveryCustomer() throws Exception {
        for (Role role : List.of(Role.SALES_MANAGER, Role.ACCOUNTANT)) {
            UUID user = role == Role.SALES_MANAGER ? world.manager() : world.accountant();
            http.asRole(role, user, get(BASE).param("customerId", world.foreign().customerId().toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.totalElements").value(1));
            http.asRole(role, user, get(BASE + "/" + world.foreign().id())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(world.foreign().id().toString()));
            http.asRole(role, user, get(BASE + "/" + world.foreign().id() + "/files/PDF"))
                    .andExpect(status().isOk());
        }
    }

    // ---- one invoice ------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("C-I I-2 IDOR: another salesperson's customer's invoice is 404 EINVOICE_NOT_FOUND on every read path - "
            + "detail, PDF, XML, signature, corrections, agreement, error notices, agreement draft - the same answer as "
            + "an id that names no invoice")
    void anotherSalespersonsInvoiceIsNotFoundOnEveryPath() throws Exception {
        UUID nothing = UUID.randomUUID();
        for (String path : readPaths()) {
            String foreign = asSale(get(BASE + "/" + world.foreign().id() + path))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.errorCode").value("EINVOICE_NOT_FOUND"))
                    .andExpect(jsonPath("$.data").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
            assertThat(foreign).as(path).doesNotContain(world.foreign().code(), world.foreign().orderNumber(),
                    "minio.test");
            String none = asSale(get(BASE + "/" + nothing + path))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            assertThat(message(foreign)).as("one answer for a foreign id and no id: " + path)
                    .isEqualTo(message(none).replace(nothing.toString(), world.foreign().id().toString()));
        }
        // The files are never signed for it: the scope is checked before the link is made.
        assertThat(signedKeysMention(world.foreign().id())).isFalse();
    }

    @Test
    @DisplayName("C-I I-2: Sales read their own customers' invoices on the same paths (owned issued, covered and "
            + "unowned drafts)")
    void salesReadTheirOwnCustomersInvoices() throws Exception {
        asSale(get(BASE + "/" + world.owned().id())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(world.owned().id().toString()));
        asSale(get(BASE + "/" + world.owned().id() + "/files/PDF")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value(org.hamcrest.Matchers.startsWith("https://minio.test/")));
        asSale(get(BASE + "/" + world.owned().id() + "/files/XML")).andExpect(status().isOk());
        asSale(get(BASE + "/" + world.owned().id() + "/signature")).andExpect(status().isOk());
        asSale(get(BASE + "/" + world.owned().id() + "/corrections")).andExpect(status().isOk());
        asSale(get(BASE + "/" + world.owned().id() + "/error-notices")).andExpect(status().isOk());
        // An invoice that corrects nothing has no agreement: the refusal of the invoice itself, not "not found".
        asSale(get(BASE + "/" + world.owned().id() + "/agreement")).andExpect(status().isConflict());
        asSale(get(BASE + "/" + world.owned().id() + "/agreement/draft")).andExpect(status().isConflict());
        for (EInvoice.Snapshot draft : List.of(world.covered(), world.unowned())) {
            asSale(get(BASE + "/" + draft.id())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(draft.id().toString()));
        }
    }

    @Test
    @DisplayName("C-I I-4: Sales are refused the register and the provider's calls (403), their own customer's "
            + "invoice included; the Sales Manager is refused the provider's calls; the accountant reads both")
    void theRegisterAndTheProviderCallsAreNotSales() throws Exception {
        String register = BASE + "/register?from=2026-01-01&to=2026-12-31";
        asSale(get(register)).andExpect(status().isForbidden());
        asSale(get(BASE + "/" + world.owned().id() + "/provider-calls")).andExpect(status().isForbidden());
        http.asRole(Role.SALES_MANAGER, world.manager(), get(BASE + "/" + world.owned().id() + "/provider-calls"))
                .andExpect(status().isForbidden());
        http.asRole(Role.SALES_MANAGER, world.manager(), get(register)).andExpect(status().isOk());
        http.asRole(Role.ACCOUNTANT, world.accountant(), get(register)).andExpect(status().isOk());
        http.asRole(Role.ACCOUNTANT, world.accountant(), get(BASE + "/" + world.foreign().id() + "/provider-calls"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("P-3: resending an invoice e-mail is einvoice-mails:UPDATE - the accountant, who lost "
            + "customer-legal-profiles:UPDATE, still resends; Sales resend too")
    void theAccountantAndSalesResendTheInvoiceEmail() throws Exception {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code = 'ACCOUNTANT' AND p.code = 'customer-legal-profiles:UPDATE'""", Long.class))
                .as("the accountant no longer holds the old guard").isZero();
        http.asRole(Role.ACCOUNTANT, world.accountant(), post(BASE + "/" + world.owned().id() + "/email"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.einvoiceId").value(world.owned().id().toString()))
                .andExpect(jsonPath("$.data.recipient").isNotEmpty());
        asSale(post(BASE + "/" + world.owned().id() + "/email")).andExpect(status().isOk());
        UUID picker = new StaffFixtures(jdbc, tx, entityManager).staff("WAREHOUSE_STAFF");
        http.asRole(Role.WAREHOUSE_STAFF, picker, post(BASE + "/" + world.owned().id() + "/email"))
                .andExpect(status().isForbidden());
    }

    /**
     * Review MINOR-3: resending is acting on the invoice, so it asks the invoice's read scope first, as every read of
     * one invoice does - another salesperson's customer's invoice is neither mailed nor confirmed to exist.
     */
    @Test
    @DisplayName("C-I: a Sale resends only an invoice they may read - another salesperson's customer's invoice is 404 "
            + "EINVOICE_NOT_FOUND, as a missing one, and nothing is mailed; its owner and the Sales Manager resend it")
    void salesResendOnlyTheInvoicesTheyMayRead() throws Exception {
        String foreignMail = BASE + "/" + world.foreign().id() + "/email";
        long requestedBefore = mailsRequested(world.foreign().id());

        asSale(post(foreignMail)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("EINVOICE_NOT_FOUND"));
        asSale(post(BASE + "/" + UUID.randomUUID() + "/email")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("EINVOICE_NOT_FOUND"));
        assertThat(mailsRequested(world.foreign().id())).as("nothing mailed for the refused Sale")
                .isEqualTo(requestedBefore);

        http.asRole(Role.SALES_STAFF, world.otherSale(), post(foreignMail)).andExpect(status().isOk());
        http.asRole(Role.SALES_MANAGER, world.manager(), post(foreignMail)).andExpect(status().isOk());
    }

    /**
     * Review question 6, against the real rule: the "issued without a buyer e-mail" notice goes to the holders of
     * einvoice-mails:UPDATE who may read the invoice ({@code EInvoiceDirectory.readers}, which the notice's listener
     * asks); the unit side is {@code EInvoiceIssuedNotificationListenerTest}.
     */
    @Test
    @DisplayName("C-I: an invoice's readers among staff - its customer's owner, the stand-in, the Sales Manager and the "
            + "accountant; not another salesperson; none for an invoice that does not exist")
    void theReadersOfAnInvoiceAreWhoMayOpenIt() {
        List<UUID> staffAsked = List.of(world.sale(), world.otherSale(), world.manager(), world.accountant());

        assertThat(directory.readers(world.foreign().id(), staffAsked))
                .containsExactlyInAnyOrder(world.otherSale(), world.manager(), world.accountant());
        assertThat(directory.readers(world.owned().id(), staffAsked))
                .containsExactlyInAnyOrder(world.sale(), world.manager(), world.accountant());
        assertThat(directory.readers(world.covered().id(), staffAsked)).as("the stand-in reads it")
                .contains(world.sale()).doesNotContain(world.otherSale());
        assertThat(directory.readers(UUID.randomUUID(), staffAsked)).isEmpty();
    }

    private long mailsRequested(UUID einvoiceId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM event_publication WHERE event_type LIKE '%EInvoiceMailRequested'
                   AND serialized_event LIKE ?""", Long.class, "%" + einvoiceId + "%");
    }

    @Test
    @DisplayName("C-I, QUYET-DINH A5: a customer given to another salesperson is not theirs on the very next request - "
            + "nothing about who may read is cached")
    void aReassignmentTakesEffectOnTheNextRequest() throws Exception {
        UUID before = people.salesperson();
        UUID after = people.salesperson();
        EInvoice.Snapshot invoice = draft(customer());
        people.own(invoice.customerId(), before);
        http.asRole(Role.SALES_STAFF, before, get(BASE + "/" + invoice.id())).andExpect(status().isOk());
        http.asRole(Role.SALES_STAFF, before, get(BASE).param("customerId", invoice.customerId().toString()))
                .andExpect(jsonPath("$.data.totalElements").value(1));

        people.own(invoice.customerId(), after);

        http.asRole(Role.SALES_STAFF, before, get(BASE + "/" + invoice.id())).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("EINVOICE_NOT_FOUND"));
        http.asRole(Role.SALES_STAFF, before, get(BASE).param("customerId", invoice.customerId().toString()))
                .andExpect(jsonPath("$.data.totalElements").value(0));
        http.asRole(Role.SALES_STAFF, after, get(BASE + "/" + invoice.id())).andExpect(status().isOk());
    }

    // ---- the assistant's listing (I-3) -------------------------------------------------------------------------------

    @Test
    @DisplayName("C-I I-3: the assistant's invoice listing (FindEInvoicesTool, the work queue) answers a salesperson "
            + "with the invoices of the customers they act for, the accountant with every customer's, nobody with none")
    void theAssistantsListingIsHeldToTheCaller() {
        EInvoiceListing.Filter ofForeign = new EInvoiceListing.Filter(List.of(), null,
                world.foreign().customerId(), null, null, null);
        EInvoiceListing.Filter ofOwned = new EInvoiceListing.Filter(List.of(), null, world.owned().customerId(), null,
                null, null);
        Instant now = clock.instant();

        assertThat(as(world.sale(), Role.SALES_STAFF, Set.of("einvoices:READ"),
                () -> listing.einvoices(ofForeign, now, 10)).totalElements()).isZero();
        assertThat(as(world.sale(), Role.SALES_STAFF, Set.of("einvoices:READ"),
                () -> listing.einvoices(ofOwned, now, 10)).items()).extracting(EInvoiceListing.EInvoiceRow::code)
                .containsExactly(world.owned().code());
        assertThat(as(world.accountant(), Role.ACCOUNTANT, Set.of("einvoices:READ", "einvoices-all-customers:READ"),
                () -> listing.einvoices(ofForeign, now, 10)).items()).extracting(EInvoiceListing.EInvoiceRow::code)
                .containsExactly(world.foreign().code());
        assertThat(listing.einvoices(ofOwned, now, 10).totalElements()).as("no user in the context").isZero();
        // The query itself holds to the customers it is handed; an empty set matches nothing.
        assertThat(listingQuery.einvoices(ofForeign, now, 10, Set.of(world.owned().customerId())).totalElements())
                .isZero();
        assertThat(listingQuery.einvoices(ofForeign, now, 10, Set.of()).totalElements()).isZero();
        assertThat(listingQuery.einvoices(ofForeign, now, 10, null).totalElements()).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------------------------------------------

    /** Every GET of one invoice the contract names (I-2), as a suffix of {@code /api/v1/einvoices/{id}}. */
    private static List<String> readPaths() {
        return List.of("", "/files/PDF", "/files/XML", "/signature", "/corrections", "/agreement",
                "/error-notices", "/agreement/draft");
    }

    private org.springframework.test.web.servlet.ResultActions asSale(MockHttpServletRequestBuilder request)
            throws Exception {
        return http.asRole(Role.SALES_STAFF, world.sale(), request);
    }

    /** The error code and message of an answer: what must not tell a foreign invoice from none. */
    private static String message(String answer) {
        return answer.replaceAll(".*\"errorCode\":\"([A-Z_]+)\".*", "$1") + "|"
                + answer.replaceAll(".*\"message\":\"([^\"]*)\".*", "$1");
    }

    private boolean signedKeysMention(UUID invoiceId) {
        return org.mockito.Mockito.mockingDetails(presigner).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("presignedDownloadUrl"))
                .anyMatch(call -> String.valueOf(call.getArgument(0)).contains(invoiceId.toString()));
    }

    /** Runs {@code call} with {@code user} in the security context, holding exactly {@code permissions}. */
    private static <T> T as(UUID user, Role role, Set<String> permissions, Supplier<T> call) {
        Jwt jwt = Jwt.withTokenValue("test").header("alg", "none").subject(user.toString())
                .claim("preferred_username", role.name().toLowerCase() + "-" + user).build();
        List<SimpleGrantedAuthority> authorities = new java.util.ArrayList<>(
                permissions.stream().map(SimpleGrantedAuthority::new).toList());
        authorities.add(new SimpleGrantedAuthority(role.authority()));
        SecurityContext before = SecurityContextHolder.getContext();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new JwtAuthenticationToken(jwt, authorities));
        SecurityContextHolder.setContext(context);
        try {
            return com.stockflow.support.WithCurrentUser.call(
                    SalesOwners.caller(user, role), DataScope.ALL, call);
        } finally {
            SecurityContextHolder.setContext(before);
        }
    }

    // ---- the invoices -------------------------------------------------------------------------------------------------

    /** A customer with a legal profile, an invoice e-mail and a SKU in stock. */
    private UUID customer() {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        confirmedOrders.legalProfile(customer);
        write("UPDATE customer.customer SET tax_code = ? WHERE id = ?",
                "03" + (10_000_000 + ThreadLocalRandom.current().nextInt(89_999_999)), customer);
        write("UPDATE customer.customer_legal_profile SET invoice_email = ? WHERE customer_id = ?",
                "ke.toan@" + customer + ".example.com", customer);
        return customer;
    }

    /** One carton delivered to the customer; the draft the listener drew up. */
    private EInvoice.Snapshot draft(UUID customer) {
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "STANDARD", true);
        CustomerSkuRows.stock(jdbc, tx, sku.sku(), 300);
        ConfirmedOrders.Confirmed confirmed = confirmedOrders.confirmed(customer,
                ConfirmedOrders.Line.cartons(sku, 1, 2_000).withTax(VatOfTheDay.standard(jdbc)));
        confirmedOrders.release(confirmed.orderId(), DemoData.WAREHOUSE_HCM, staff);
        orders.startPicking(confirmed.orderId(), staff);
        OrderSummary order = orders.markPacked(confirmed.orderId(), staff);
        UUID shipment = ShipmentRows.ready(jdbc, tx, order.orderId(), UUID.randomUUID());
        orders.recordHandover(order.orderId(), new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(order.lines().getFirst().lineId(), 50)), Instant.now(), staff));
        orders.recordShipmentDelivered(order.orderId(), shipment, staff);
        Await.until("the draft e-invoice of shipment " + shipment, ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM invoicing.einvoice WHERE shipment_id = ?", Long.class, shipment) == 1);
        return queries.get(jdbc.queryForObject("SELECT id FROM invoicing.einvoice WHERE shipment_id = ?", UUID.class,
                shipment));
    }

    private EInvoice.Snapshot issued(UUID customer, UUID accountant) {
        EInvoice.Snapshot draft = draft(customer);
        EInvoice.Snapshot issued = FirstSend.issue(issuance, queries, draft.id(), draft.version(), accountant);
        assertThat(issued.status()).isEqualTo(EInvoiceStatus.ISSUED);
        return issued;
    }

    /** Hikari runs without auto-commit: a write outside a transaction would be rolled back. */
    private void write(String sql, Object... values) {
        tx.executeWithoutResult(status -> jdbc.update(sql, values));
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }
}
