package com.stockflow.assistant.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.catalog.api.CatalogService;
import com.stockflow.catalog.api.PriceSchedule;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.support.TestUsers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * getCustomerPrice (ROLE-6) since B2.4: no customer-specific price exists, so the tool answers with the standard price of
 * the variant a customer's SKU was drawn on, a reference only (P3) - the tier a quantity falls in, of the customer
 * nothing but its name and status, and never a cost.
 */
class GetCustomerPriceToolTest {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final CustomerSummary ABC = new CustomerSummary(UUID.randomUUID(), UUID.randomUUID(),
            "Công ty In Ly ABC", "mua-hang@abc.example.vn", "0903123456", "0312345678", UUID.randomUUID(), "ACTIVE",
            3, Instant.now());
    private static final String OWN = "LY-KRAFT-12OZ-ABC-001";
    private static final String VARIANT = "LY-KRAFT-12OZ";

    private final CatalogService catalog = mock(CatalogService.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final CurrentUserProvider users = mock(CurrentUserProvider.class);
    private final CustomerSkus skus = mock(CustomerSkus.class);
    private final GetCustomerPriceTool tool = new GetCustomerPriceTool(catalog, customers, users, null, skus);

    /** ABC's own SKU drawn on the catalogue variant LY-KRAFT-12OZ, and the variant's standard price by carton. */
    @BeforeEach
    void signedIn() {
        when(users.current()).thenReturn(Optional.of(TestUsers.builder().role(Role.SALES_STAFF).scope(DataScope.ALL)
                .can("catalog-standard-prices", Action.READ).can("customer-customers", Action.READ).build()));
        when(customers.list(any())).thenReturn(PageResponse.of(List.of(ABC), 0, CustomerMatch.SEARCHED, 1));
        when(skus.find(OWN)).thenReturn(Optional.of(new CustomerSku(UUID.randomUUID(), UUID.randomUUID(), OWN,
                "Ly kraft 12oz in logo ABC", ABC.customerId(), UUID.randomUUID(), UUID.randomUUID(), VARIANT,
                "ACTIVE")));
        when(skus.find(VARIANT)).thenReturn(Optional.empty());
        when(catalog.standardPrice(VARIANT)).thenReturn(Optional.of(new PriceSchedule(VARIANT, 50,
                List.of(new PriceSchedule.Tier(50, Money.vnd(1_900)), new PriceSchedule.Tier(200, Money.vnd(1_700))),
                PriceSchedule.Measure.CARTON)));
    }

    private static ToolArguments arguments(String customer, String sku, int quantity) {
        return ToolArguments.parse(JSON, "{\"customer\":\"" + customer + "\",\"sku\":\"" + sku + "\",\"quantity\":"
                + quantity + "}");
    }

    @Test
    @DisplayName("the standard price of the variant the customer's SKU was drawn on, said to be one, and the tier a "
            + "quantity falls in: the last starting at or below it")
    void standardPriceBehindTheCustomersSku() {
        GetCustomerPriceTool.Answer between = tool.run(arguments("ABC", "ly-kraft-12oz-abc-001", 120));
        GetCustomerPriceTool.Answer atTheStep = tool.run(arguments("ABC", OWN, 200));

        assertThat(between.standardPriceOf()).isEqualTo(VARIANT);
        assertThat(between.sku()).isEqualTo(OWN);
        assertThat(between.measure()).isEqualTo("CARTON");
        assertThat(between.moq()).isEqualTo(50);
        assertThat(between.currency()).isEqualTo("VND");
        assertThat(between.tiers()).extracting(GetCustomerPriceTool.Tier::minQuantity,
                        GetCustomerPriceTool.Tier::unitPrice)
                .containsExactly(tuple(50, BigDecimal.valueOf(1_900)), tuple(200, BigDecimal.valueOf(1_700)));
        assertThat(between.tierForQuantity().unitPrice()).isEqualTo(BigDecimal.valueOf(1_900));
        assertThat(between.belowMoq()).isFalse();
        assertThat(atTheStep.tierForQuantity().minQuantity()).isEqualTo(200);
        assertThat(between.note()).isNull();
        assertThat(between.customerName().name()).isEqualTo("Công ty In Ly ABC");
        assertThat(between.customerStatus()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("B2.4: the tool reads no customer price and tells the model there is none, nor any cost")
    void noCustomerPriceAndNoCost() {
        String spec = tool.spec().toString();

        assertThat(spec).contains("NO customer-specific price", "reference only", "Never state or guess a cost");
        assertThat(spec).doesNotContain("CUSTOMER_PRICE");
        assertThat(tool.mirrors()).isEqualTo("GET /api/v1/catalog/standard-prices/{sku}");
        assertThat(java.util.Arrays.stream(GetCustomerPriceTool.Answer.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .doesNotContain("priceKind").noneMatch(name -> name.toLowerCase(java.util.Locale.ROOT).contains("cost"));
    }

    @Test
    @DisplayName("under the first tier there is no reference for the quantity")
    void belowTheMinimum() {
        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", OWN, 49));

        assertThat(answer.belowMoq()).isTrue();
        assertThat(answer.tierForQuantity()).isNull();
        assertThat(answer.tiers()).hasSize(2);
    }

    @Test
    @DisplayName("no quantity asked: the schedule alone, no tier picked")
    void noQuantity() {
        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", OWN, 0));

        assertThat(answer.quantity()).isNull();
        assertThat(answer.tierForQuantity()).isNull();
        assertThat(answer.belowMoq()).isNull();
    }

    @Test
    @DisplayName("the SKU is trimmed and upper-cased first, as the screen does, so a lower-case code still finds it")
    void skuAsTheScreenReadsIt() {
        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", " ly-kraft-12oz-abc-001 ", 0));

        verify(skus).find(OWN);
        verify(catalog).standardPrice(VARIANT);
        assertThat(answer.sku()).isEqualTo(OWN);
    }

    @Test
    @DisplayName("asked about the catalogue variant itself: its standard price, with a note that the customer is "
            + "quoted for its own SKU drawn on it")
    void variantItself() {
        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", VARIANT, 0));

        assertThat(answer.standardPriceOf()).isEqualTo(VARIANT);
        assertThat(answer.note()).contains("catalogue variant", "own SKU drawn on it");
    }

    @Test
    @DisplayName("another customer's SKU gets no price, not even the standard one, and its owner is not named")
    void anotherCustomersSku() {
        UUID otherCustomer = UUID.randomUUID();
        when(skus.find("LY-KRAFT-12OZ-XYZ-004")).thenReturn(Optional.of(new CustomerSku(UUID.randomUUID(),
                UUID.randomUUID(), "LY-KRAFT-12OZ-XYZ-004", "Ly kraft 12oz in logo XYZ", otherCustomer,
                UUID.randomUUID(), UUID.randomUUID(), VARIANT, "ACTIVE")));

        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", "LY-KRAFT-12OZ-XYZ-004", 100));

        assertThat(answer.standardPriceOf()).isNull();
        assertThat(answer.tiers()).isEmpty();
        assertThat(answer.note()).contains("not one of this customer's own SKUs", "never say whose");
        verify(catalog, never()).standardPrice(anyString());
    }

    @Test
    @DisplayName("no standard price behind the SKU: a note, never a price - there is no customer, list or group price")
    void noPrice() {
        when(catalog.standardPrice(VARIANT)).thenReturn(Optional.empty());
        when(skus.find("EVAL-NOPE")).thenReturn(Optional.empty());

        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", OWN, 100));
        GetCustomerPriceTool.Answer unknown = tool.run(arguments("ABC", "EVAL-NOPE", 100));

        assertThat(answer.tiers()).isEmpty();
        assertThat(answer.moq()).isNull();
        assertThat(answer.note()).contains("No standard price stands behind " + OWN,
                "no customer-specific, list or group price", "checking the code");
        assertThat(answer.customerName().name()).isEqualTo("Công ty In Ly ABC");
        assertThat(unknown.tiers()).isEmpty();
    }

    @Test
    @DisplayName("text that names no customer exactly asks for no price at all, and offers the candidates")
    void noCustomerNoPrice() {
        CustomerSummary other = new CustomerSummary(UUID.randomUUID(), null, "Công ty ABC Sài Gòn", "x@example.vn",
                null, null, null, "BLOCKED", 0, Instant.now());
        when(customers.list(any())).thenReturn(PageResponse.of(List.of(ABC, other), 0, CustomerMatch.SEARCHED, 2));

        GetCustomerPriceTool.Answer answer = tool.run(arguments("ABC", OWN, 10_000));

        verifyNoInteractions(catalog);
        assertThat(answer.tiers()).isEmpty();
        assertThat(answer.customerName()).isNull();
        assertThat(answer.candidates()).extracting(candidate -> candidate.customerName().name(),
                CustomerMatch.Candidate::status).containsExactly(tuple("Công ty In Ly ABC", "ACTIVE"),
                tuple("Công ty ABC Sài Gòn", "BLOCKED"));
        assertThat(answer.note()).contains("ask which one");
    }

    @Test
    @DisplayName("of the customer only its name and status leave: no e-mail, phone, tax code or id")
    void noContactDetails() throws Exception {
        String sent = JSON.writeValueAsString(tool.run(arguments("0312345678", OWN, 100)));

        assertThat(sent).contains("Công ty In Ly ABC")
                .doesNotContain("mua-hang@abc.example.vn", "0903123456", "0312345678", ABC.customerId().toString(),
                        ABC.userId().toString(), ABC.segmentId().toString());
    }

    @Test
    @DisplayName("a portal customer is refused before any customer is looked up")
    void backOfficeOnly() {
        when(users.current()).thenReturn(Optional.of(TestUsers.builder().role(Role.CUSTOMER).scope(DataScope.ALL)
                .can("catalog-standard-prices", Action.READ).can("customer-customers", Action.READ).build()));

        assertThatThrownBy(() -> tool.run(arguments("ABC", OWN, 0)))
                .isInstanceOfSatisfying(BusinessException.class,
                        refused -> assertThat(refused.errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        verifyNoInteractions(customers, catalog);
    }

    @Test
    @DisplayName("without the customer list, the customer is named exactly; a fragment shows no names and asks no "
            + "price")
    void coordinatorNamesTheCustomerExactly() {
        when(users.current()).thenReturn(Optional.of(TestUsers.builder().role(Role.SALES_STAFF)
                .scope(DataScope.ALL).can("catalog-standard-prices", Action.READ).build()));

        GetCustomerPriceTool.Answer fragment = tool.run(arguments("ABC", OWN, 0));
        GetCustomerPriceTool.Answer exact = tool.run(arguments("Công ty In Ly ABC", OWN, 0));

        assertThat(fragment.candidates()).isEmpty();
        assertThat(fragment.tiers()).isEmpty();
        assertThat(fragment.note()).doesNotContain("Công ty In Ly ABC");
        assertThat(exact.tiers()).hasSize(2);
        verify(catalog).standardPrice(VARIANT);
    }

    @Test
    @DisplayName("the answer says what the tiers count and how many pieces a carton holds, so 10,000 cups is never "
            + "read as 10,000 cartons; the quantity description says so too")
    void measureAndCarton() {
        UomConversionService units = mock(UomConversionService.class);
        // The SKU's one carton (01 BR-03): the base unit has no row of its own since V20261226000200.
        when(units.conversionsOf(any())).thenReturn(java.util.Map.of(OWN, List.of(unit("CARTON", 50))));
        GetCustomerPriceTool withUnits = new GetCustomerPriceTool(catalog, customers, users, units, skus);

        GetCustomerPriceTool.Answer answer = withUnits.run(arguments("ABC", OWN, 200));

        assertThat(answer.measure()).isEqualTo("CARTON");
        assertThat(answer.unitsPerCarton()).isEqualTo(50);
        assertThat(answer.tierForQuantity().minQuantity()).isEqualTo(200);
        assertThat(tool.spec().toString()).contains("never a number of cartons", "unitsPerCarton");

        // Units that cannot be read leave the size out; the price still answers.
        when(units.conversionsOf(any())).thenThrow(new IllegalStateException("database gone"));
        GetCustomerPriceTool.Answer unread = withUnits.run(arguments("ABC", OWN, 0));
        assertThat(unread.unitsPerCarton()).isNull();
        assertThat(unread.measure()).isEqualTo("CARTON");
        assertThat(unread.tiers()).hasSize(2);
    }

    private static UomConversion unit(String code, int factor) {
        return new UomConversion(UUID.randomUUID(), OWN, code, factor, null, null, null, null, true, 0);
    }

    @Test
    @DisplayName("a malformed SKU is the model's to correct, not a lookup")
    void malformedSku() {
        assertThatThrownBy(() -> tool.run(arguments("ABC", "ly 12oz", 0)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(catalog);
    }
}
