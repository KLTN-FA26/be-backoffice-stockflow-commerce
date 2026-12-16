package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.domain.PlateRetiredKind;
import com.stockflow.order.internal.domain.PlateSetCause;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.QuoteProjects;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The plate-fee rule (B2.5, {@code PlateFeeRule}) over the sets owner decision D3 creates, which the two lanes could not
 * test against each other: a full set made for a revision whose PARTIAL set lost its base is a remake of that PARTIAL
 * set (REMAKE_WORN, the customer's; REMAKE_WORKSHOP, the company's), and a PARTIAL set moved onto its base's remake
 * keeps its own making and its own fee. One making, one fee - whichever way the plates came to be made.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false"})
class QuotePlateFeeFullSetIntegrationTest {

    /** What {@link PlateSetRows#partial} gives the revision's own plate. */
    private static final BigDecimal PARTIAL_COST = new BigDecimal("600000");
    private static final BigDecimal FULL_SET_COST = new BigDecimal("1800000");

    @Autowired Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;
    @Autowired CustomerService customers;
    @Autowired PlateSetService plateSets;
    @Autowired com.stockflow.order.api.PlateCostsBorne borne;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID coordinator;
    private UUID customerId;

    @BeforeEach
    void setUp() {
        sales = staff(Role.SALES_STAFF);
        coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Du Bo', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "fullset-" + customerId + "@example.com"));
        customers.addAddress(customerId, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh", "VN", null, true, null));
    }

    private CurrentUser staff(Role role) {
        UUID id = tx.execute(s -> ReferenceRows.user(entityManager));
        return new CurrentUser(id, role.name().toLowerCase() + "-" + id, Set.of(role), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
    }

    /** A parent SKU whose kept set was made a month ago, and a revision SKU remaking part of it (PARTIAL, not made). */
    private record World(String revisionSku, UUID base, UUID partial) {
    }

    private World world() {
        CustomerSkuRows.Issued parent = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD",
                false);
        CustomerSkuRows.Issued revision = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10, "STANDARD",
                false);
        UUID producer = jdbc.queryForObject("SELECT id FROM ordering.producer WHERE status = 'ACTIVE' ORDER BY code, "
                + "id LIMIT 1", UUID.class);
        UUID base = tx.execute(s -> PlateSetRows.notMade(jdbc, parent.id()));
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, base, producer,
                LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).minusMonths(1)));
        UUID partial = tx.execute(s -> PlateSetRows.partial(jdbc, revision.id(), base));
        return new World(revision.sku(), base, partial);
    }

    private long version(UUID set) {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, set);
    }

    private UUID feeOrderOf(UUID set) {
        return jdbc.queryForObject("SELECT fee_order_id FROM ordering.plate_set WHERE id = ?", UUID.class, set);
    }

    /** The base a PARTIAL set prints with (SOAT-CODE-9 BLOCKER-2: base_set_id, not based_on_set_id). */
    private UUID baseOf(UUID set) {
        return jdbc.queryForObject("SELECT base_set_id FROM ordering.plate_set WHERE id = ?", UUID.class, set);
    }

    private Quotes.Draft draft(String sku, List<Quotes.Fee> fees) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                List.of(new Quotes.Line(sku, 3, List.of(new Quotes.Tier(2, new BigDecimal("3000"))))), null, fees);
    }

    private Quotes.QuoteView drafted(String sku, List<Quotes.Fee> fees) {
        return quotes.create(sales, QuoteProjects.create(jdbc, UUID.randomUUID(), customerId, draft(sku, fees)));
    }

    private SendableQuotes sendable() {
        return new SendableQuotes(quotes, freightBudgets, customers, jdbc, tx, entityManager);
    }

    private Quotes.QuoteView accepted(Quotes.QuoteView draft) {
        Quotes.QuoteView sent = sendable().send(sales, draft.id(), quotes.get(sales, draft.id()).version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        return quotes.accept(portal, sent.id(), new Quotes.Acceptance(quotes.get(portal, sent.id()).version(),
                Map.of()));
    }

    private UUID converted(Quotes.QuoteView accepted) {
        return quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(), null, null))
                .convertedOrder().orderId();
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    /** The revision's order carries its PARTIAL set's fee; then its base is retired {@code kind}. */
    private UUID carriedThenBaseRetired(World world, PlateRetiredKind kind) {
        UUID orderId = converted(accepted(drafted(world.revisionSku(), List.of())));
        assertThat(feeOrderOf(world.partial())).as("the customer paid the PARTIAL set").isEqualTo(orderId);
        plateSets.retire(world.base(), version(world.base()), kind, "qa", coordinator);
        return orderId;
    }

    private com.stockflow.order.api.PlateCostsBorne.PlateCostBorne borneRowOf(UUID set) {
        UUID producer = jdbc.queryForObject("SELECT id FROM ordering.producer WHERE status = 'ACTIVE' ORDER BY code, "
                + "id LIMIT 1", UUID.class);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, set, producer, today));
        return borne.madeBetween(today, today).stream().filter(r -> r.plateSetId().equals(set)).findFirst()
                .orElse(null);
    }

    @Test
    @DisplayName("QUYET-DINH C3 MAJOR #4: a full set the customer owes over a PARTIAL set already paid for takes that "
            + "order over - the customer pays once, the company bears the full set's excess")
    void aCustomersFullSetOverAPaidPartialTakesItsOrderOver() {
        World world = world();
        UUID orderId = carriedThenBaseRetired(world, PlateRetiredKind.WORN);
        PlateSetService.PlateSetView full = plateSets.fullSet(world.partial(), version(world.partial()),
                PlateSetCause.REMAKE_WORN, FULL_SET_COST, null, coordinator);

        assertThat(feeOrderOf(full.id())).as("taken over").isEqualTo(orderId);
        assertThat(drafted(world.revisionSku(), List.of()).fees()).as("not charged again").isEmpty();
        assertThat(borneRowOf(full.id())).satisfies(row -> {
            assertThat(row.kind()).isEqualTo(com.stockflow.order.api.PlateCostsBorne.Kind.FULL_SET_EXCESS);
            assertThat(row.amount()).isEqualByComparingTo(FULL_SET_COST.subtract(PARTIAL_COST));
            assertThat(row.orderId()).isEqualTo(orderId);
        });
    }

    @Test
    @DisplayName("QUYET-DINH C3 MAJOR #4: the company's full set over a PARTIAL set already paid for - the fee stays on "
            + "the replaced set, and the company bears only what the full set cost beyond it")
    void theCompanysFullSetOverAPaidPartialBearsOnlyTheExcess() {
        World world = world();
        UUID orderId = carriedThenBaseRetired(world, PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP);
        PlateSetService.PlateSetView full = plateSets.fullSet(world.partial(), version(world.partial()),
                PlateSetCause.REMAKE_WORKSHOP, FULL_SET_COST, null, coordinator);

        assertThat(feeOrderOf(full.id())).as("a set the company bears carries no fee").isNull();
        assertThat(feeOrderOf(world.partial())).as("what the customer paid stays where it was paid").isEqualTo(orderId);
        assertThat(drafted(world.revisionSku(), List.of()).fees()).as("not charged again").isEmpty();
        assertThat(borneRowOf(full.id())).satisfies(row -> {
            assertThat(row.kind()).isEqualTo(com.stockflow.order.api.PlateCostsBorne.Kind.FULL_SET_EXCESS);
            assertThat(row.amount()).as("1,800,000 less the 600,000 the order paid")
                    .isEqualByComparingTo(FULL_SET_COST.subtract(PARTIAL_COST));
            assertThat(row.orderId()).isEqualTo(orderId);
        });
    }

    @Test
    @DisplayName("Base worn out, a full set for the revision: the customer's remake - the quote requires the fee at the "
            + "full set's cost, and its order carries that making")
    void aWornBasesFullSetIsTheCustomers() {
        World world = world();
        plateSets.retire(world.base(), version(world.base()), PlateRetiredKind.WORN, "Mòn", coordinator);
        PlateSetService.PlateSetView full = plateSets.fullSet(world.partial(), version(world.partial()),
                PlateSetCause.REMAKE_WORN, FULL_SET_COST, null, coordinator);
        assertThat(full.companyBorne()).isFalse();

        Quotes.QuoteView draft = drafted(world.revisionSku(), List.of());
        assertThat(draft.fees()).singleElement().satisfies(fee -> {
            assertThat(fee.kind()).isEqualTo(FeeKind.PLATE_FEE);
            assertThat(fee.amount()).as("prefilled with the full set's cost").isEqualByComparingTo(FULL_SET_COST);
        });
        Quotes.PlateFeeCheck check = draft.priceCheck().plateFees().getFirst();
        assertThat(check.decision()).isEqualTo("REQUIRED");
        assertThat(check.reason()).isEqualTo("REMAKE");

        Quotes.QuoteView accepted = accepted(draft);
        assertThat(jdbc.queryForMap("SELECT plate_set_id, plate_cause FROM ordering.quote_fee_line WHERE quote_id = ? "
                + "AND kind = 'PLATE_FEE'", accepted.id()))
                .containsEntry("plate_set_id", full.id()).containsEntry("plate_cause", "REMAKE_WORN");
        UUID orderId = converted(accepted);
        assertThat(feeOrderOf(full.id())).as("the order carries the full set's making").isEqualTo(orderId);
        assertThat(feeOrderOf(world.partial())).as("the replaced PARTIAL set carries nothing").isNull();
        assertThat(drafted(world.revisionSku(), List.of()).priceCheck().plateFees().getFirst().reason())
                .as("charged once").isEqualTo("FEE_CARRIED");
    }

    @Test
    @DisplayName("Base damaged by the workshop, a full set for the revision: the company's - the plate fee is refused, "
            + "and the quote is sent and converted without one")
    void aWorkshopDamagedBasesFullSetIsTheCompanys() {
        World world = world();
        plateSets.retire(world.base(), version(world.base()), PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP,
                "Xưởng làm mất", coordinator);
        PlateSetService.PlateSetView full = plateSets.fullSet(world.partial(), version(world.partial()),
                PlateSetCause.REMAKE_WORKSHOP, FULL_SET_COST, null, coordinator);
        assertThat(full.companyBorne()).isTrue();

        assertThatThrownBy(() -> drafted(world.revisionSku(),
                List.of(new Quotes.Fee(FeeKind.PLATE_FEE, world.revisionSku(), FULL_SET_COST))))
                .as("a typed fee is refused").extracting(QuotePlateFeeFullSetIntegrationTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        Quotes.QuoteView draft = drafted(world.revisionSku(), List.of());
        assertThat(draft.fees()).isEmpty();
        Quotes.PlateFeeCheck check = draft.priceCheck().plateFees().getFirst();
        assertThat(check.decision()).isEqualTo("REFUSED");
        assertThat(check.reason()).isEqualTo("COMPANY_BORNE");
        converted(accepted(draft));
        assertThat(feeOrderOf(full.id())).as("a making the company bears is never recorded").isNull();
    }

    @Test
    @DisplayName("SOAT-CODE-9 BLOCKER-1: a PARTIAL set moved onto its base's remake keeps its own making, and the "
            + "remade base nobody paid for is charged with it on the revision's fee - both recorded on its order")
    void aPartialSetOnARemadeBaseKeepsItsOwnFee() {
        World world = world();
        Quotes.PlateFeeCheck before = drafted(world.revisionSku(), List.of()).priceCheck().plateFees().getFirst();
        assertThat(before.reason()).isEqualTo("FIRST_MAKING");
        assertThat(before.floorAmount()).isEqualByComparingTo(PARTIAL_COST);

        plateSets.retire(world.base(), version(world.base()), PlateRetiredKind.WORN, "Mòn", coordinator);
        PlateSetService.PlateSetView remade = plateSets.remake(world.base(), version(world.base()),
                PlateSetCause.REMAKE_WORN, new BigDecimal("1300000"), false, null, null, null, coordinator);
        assertThat(baseOf(world.partial())).as("adopted").isEqualTo(remade.id());

        Quotes.QuoteView draft = drafted(world.revisionSku(), List.of());
        Quotes.PlateFeeCheck after = draft.priceCheck().plateFees().getFirst();
        BigDecimal both = PARTIAL_COST.add(new BigDecimal("1300000"));
        assertThat(after.decision()).isEqualTo(before.decision());
        assertThat(after.reason()).isEqualTo(before.reason());
        assertThat(after.floorAmount()).as("its own plates and the base made again").isEqualByComparingTo(both);
        assertThat(draft.fees()).singleElement()
                .satisfies(fee -> assertThat(fee.amount()).isEqualByComparingTo(both));

        UUID orderId = converted(accepted(draft));
        assertThat(feeOrderOf(world.partial())).as("the revision's own making").isEqualTo(orderId);
        assertThat(feeOrderOf(remade.id())).as("the remade base, charged with it").isEqualTo(orderId);
        assertThat(drafted(world.revisionSku(), List.of()).priceCheck().plateFees().getFirst().reason())
                .isEqualTo("FEE_CARRIED");
    }
}
