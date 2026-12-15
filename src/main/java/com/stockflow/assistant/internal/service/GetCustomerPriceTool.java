package com.stockflow.assistant.internal.service;

import com.stockflow.assistant.internal.domain.ToolSpec;
import com.stockflow.catalog.api.CatalogService;
import com.stockflow.catalog.api.PriceSchedule;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * ROLE-6: the reference price of a customer's SKU - "Công ty ABC lấy 500 thùng ly kraft 12oz thì giá tham khảo bao
 * nhiêu?". Since B2.4 (owner decision 15/12/2026; ADR-0021) there is <b>no customer-specific price</b>: no price list per
 * customer, none per customer group. A quote is priced from the SKU's cost and the margin bands (its floor and its
 * suggested price, on the quote's price check), so the one price this tool can give is the <b>standard price</b> of the
 * catalogue variant (quy cach) the SKU was drawn on, which the Sales Manager keeps for a usual print as a reference only
 * (P3): it enters no check, and a quote is never measured against it.
 *
 * <p><b>Which variant.</b> The customer's own SKU: the variant behind it, through {@code product :: api}
 * {@link CustomerSkus}, its price through {@code CatalogService.standardPrice}. A catalogue variant asked about itself:
 * its own standard price, said to be one. Another customer's SKU gets no price at all (13 BR-02: this customer cannot be
 * quoted it), and whose it is stays unsaid. The tool carries the standard-price screen's permission
 * ({@code catalog-standard-prices:READ}). <b>Never a cost</b>: the cost of a SKU is the Accountant's and no tool reads
 * it. The {@code api} methods pass the SKU on as given while the screen trims and upper-cases it, so the tool normalises
 * it the same way ({@link Sku}): "eval-lid-90" would otherwise find no row.</p>
 *
 * <p><b>The tier for a quantity</b> is the last tier starting at or below it. Under the first tier the quantity is
 * below the price's minimum. Worked out here, so the model never picks a tier from a table itself.</p>
 *
 * <p><b>The customer</b> is resolved by {@link CustomerMatch}: a caller who may list customers is offered the names a
 * fragment matches; one who may not names the customer exactly. Only the company name and the account status come
 * back - no contact, e-mail, phone or tax code - and the name goes to the model as an alias (ADR-0018).</p>
 *
 * <p><b>What the numbers count.</b> A standard price counts whole cartons by definition, while users count in pieces:
 * "10.000 ly" passed as the quantity was read as 10,000 cartons, fifty times the order. So the answer carries the
 * measure (CARTON) and, when the SKU has one, its carton's pieces ({@code unitsPerCarton}, the carton unit a quote is
 * written in: {@code UomConversion.cartonOf}), and the quantity argument says in what it is counted. The pack size is
 * read through {@code inventory :: api} as the stock tools read it ({@link Packing}); unreadable, it is left out and the
 * price still answers.</p>
 *
 * <p><b>No validity dates.</b> A standard price has none; it applies until someone changes it.</p>
 */
@Component
class GetCustomerPriceTool implements AssistantTool {

    private static final Logger log = LoggerFactory.getLogger(GetCustomerPriceTool.class);

    /** A quantity beyond any order of cups and lids; larger is a typing error, not a question. */
    static final int MAX_QUANTITY = 100_000_000;

    private static final ToolSpec SPEC = new ToolSpec("getCustomerPrice",
            "The reference price for this customer's SKU: the standard price of the catalogue variant the SKU was "
                    + "drawn on (standardPriceOf names that variant), kept by the Sales Manager for a usual print (a "
                    + "1-2 colour logo). There is NO customer-specific price and no list or group price: never say a "
                    + "price was agreed with or set for this customer. A standard price is a reference only: a quote "
                    + "is priced from the SKU's cost by its floor and suggested price, which the quote's price check "
                    + "shows, and a design in more colours is priced up from the reference. Never state or guess a "
                    + "cost or a margin. measure says what minQuantity, moq and quantity count: CARTON, whole cartons; "
                    + "unitsPerCarton is the pieces in one carton of the SKU, when it has a carton. tiers: from "
                    + "minQuantity on, unitPrice per piece in currency; moq is the first tier's quantity. Always name "
                    + "the measure with a quantity: '200 cartons (10,000 pieces)', never a bare number. Give a "
                    + "quantity to be told which tier applies (tierForQuantity, the last tier starting at or below "
                    + "it): when belowMoq is true there is no reference for that quantity, so say the quantity is under "
                    + "the reference's minimum. Never pick a tier yourself. Prices have no validity dates. "
                    + "customerStatus is the customer account's: anything but ACTIVE means the customer can be neither "
                    + "quoted nor sold to now, so say so beside the price. The customer is named as the user named it: "
                    + "the company name, whole or in part, or its tax code. When it does not name exactly one "
                    + "customer, no price is returned and the note says what to ask; candidates, when given, are the "
                    + "customers that matched, by name: list them and ask which. When there is no reference, or the SKU "
                    + "is not this customer's, the note says so. It returns no customer contact details. For a product "
                    + "named in words, call searchCatalog first for its SKU. When the user gives quantities per design "
                    + "or per line of one order, call once with their sum.",
            ToolSchema.object()
                    .string("customer", "The customer as the user named it, every word kept: the company name whole "
                            + "or in part, words such as Công ty, Cửa hàng or Khách hàng included, since they can be "
                            + "part of the registered name; or its tax code")
                    .string("sku", "The SKU exactly as the user or an earlier answer gave it")
                    .integer("quantity", "The total quantity of this SKU in the one quote asked about, every line "
                            + "counted together, IN WHOLE CARTONS. A number of cups, lids or pieces ('10.000 ly', "
                            + "'5.000 cái') is never a number of cartons: when the user counted pieces, pass 0 first, "
                            + "then pass pieces divided by unitsPerCarton only when it divides exactly, saying so, and "
                            + "otherwise ask how many cartons. 1 to " + MAX_QUANTITY + ", 0 when the user gave none")
                    .build());

    private final CatalogService catalog;
    private final CustomerService customers;
    private final CurrentUserProvider currentUsers;
    private final UomConversionService units;
    private final CustomerSkus customerSkus;

    /**
     * @param units the pack sizes; null (a test without them) answers without {@code unitsPerCarton}
     */
    GetCustomerPriceTool(CatalogService catalog, CustomerService customers, CurrentUserProvider currentUsers,
                         UomConversionService units, CustomerSkus customerSkus) {
        this.catalog = catalog;
        this.customers = customers;
        this.currentUsers = currentUsers;
        this.units = units;
        this.customerSkus = customerSkus;
    }

    @Override
    public ToolSpec spec() {
        return SPEC;
    }

    @Override
    public String mirrors() {
        return "GET /api/v1/catalog/standard-prices/{sku}";
    }

    @Override
    @RequiresPermission(resource = ToolPermissions.STANDARD_PRICES, action = Action.READ)
    public Answer run(ToolArguments arguments) {
        CurrentUser user = currentUsers.current()
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
        // The customer list is the back office's; a portal account holds customer-customers:READ for its own profile.
        ScopeGuards.requireBackOffice(user);
        String customerText = arguments.text("customer", 200);
        String sku = new Sku(arguments.text("sku", Sku.MAX_LENGTH)).code();
        int quantity = arguments.integer("quantity", 0, MAX_QUANTITY);
        CustomerMatch customer = CustomerMatch.find(customers, customerText,
                user.can(ToolPermissions.CUSTOMERS, Action.READ), arguments.pseudonyms());
        if (!customer.found()) {
            return Answer.noCustomer(sku, customer);
        }
        Integer asked = quantity == 0 ? null : quantity;
        Optional<CustomerSku> customerSku = customerSkus.find(sku);
        if (customerSku.isPresent() && !customer.customerId().equals(customerSku.get().ownerCustomerId())) {
            // 13 BR-02: another customer's SKU is not this customer's to be quoted; whose it is stays unsaid.
            return Answer.notTheirs(customer, sku);
        }
        // The customer's own SKU: the standard price of the variant it was drawn on. A catalogue variant (no owner):
        // its own standard price, said to be one. An unknown code finds none.
        String variant = customerSku.map(CustomerSku::sourceSku).orElse(sku);
        Optional<PriceSchedule> standard = variant == null ? Optional.empty() : catalog.standardPrice(variant);
        if (standard.isEmpty()) {
            return Answer.noPrice(customer, sku);
        }
        return Answer.of(customer, sku, standard.get(), standard.get().sku(), unitsPerCarton(sku), asked,
                customerSku.isPresent() ? null : variantNote(sku));
    }

    private static String variantNote(String sku) {
        return sku + " is a catalogue variant, not one of this customer's own SKUs: this is its standard price. A "
                + "quote is written for the customer's own SKU drawn on it, which the customer gets once its design is "
                + "approved.";
    }

    /**
     * The pieces in the SKU's carton, the unit a quote is written in ({@link UomConversion#cartonOf}); null when it has
     * none, or several and none the shipping one, or the units cannot be read: the price answers without it.
     */
    private Integer unitsPerCarton(String sku) {
        if (units == null) {
            return null;
        }
        try {
            return UomConversion.cartonOf(units.conversionsOf(List.of(new Sku(sku))).getOrDefault(sku, List.of()))
                    .map(UomConversion::factor).orElse(null);
        } catch (RuntimeException unreadable) {
            log.warn("Assistant price answer without the carton size of {}: the units could not be read", sku,
                    unreadable);
            return null;
        }
    }

    /**
     * @param sku             the SKU asked about, as the catalog spells it
     * @param standardPriceOf the variant whose standard price it is; null without a price
     * @param measure         what {@code moq}, the tiers' {@code minQuantity} and {@code quantity} count: CARTON; null
     *                        without a price
     * @param unitsPerCarton  pieces in one carton of the SKU; null when it has no single carton unit or without a price
     * @param moq             the first tier's quantity
     * @param tierForQuantity the tier {@code quantity} falls in; null without a quantity, or below the minimum
     * @param belowMoq        the quantity asked is under {@code moq}; null without a quantity
     * @param candidates      the customers the text matched, when it named none exactly
     * @param note            why there is no price, when there is none
     */
    record Answer(CustomerName customerName, String customerStatus, String sku, String standardPriceOf,
                  String measure, Integer unitsPerCarton, Integer moq, String currency, List<Tier> tiers,
                  Integer quantity, Tier tierForQuantity, Boolean belowMoq, List<CustomerMatch.Candidate> candidates,
                  String note) {

        static Answer of(CustomerMatch customer, String sku, PriceSchedule schedule, String standardPriceOf,
                         Integer unitsPerCarton, Integer quantity, String note) {
            List<Tier> tiers = schedule.tiers().stream()
                    .map(tier -> new Tier(tier.minQuantity(), tier.unitPrice().amount())).toList();
            Optional<Tier> applies = quantity == null ? Optional.empty() : tiers.stream()
                    .filter(tier -> tier.minQuantity() <= quantity)
                    .max(Comparator.comparingInt(Tier::minQuantity));
            String currency = schedule.tiers().isEmpty() ? null
                    : schedule.tiers().getFirst().unitPrice().currency().getCurrencyCode();
            return new Answer(customer.customerName(), customer.status(), sku, standardPriceOf,
                    schedule.measure() == null ? null : schedule.measure().name(), unitsPerCarton, schedule.moq(),
                    currency, tiers, quantity, applies.orElse(null), quantity == null ? null : applies.isEmpty(),
                    List.of(), note);
        }

        static Answer noCustomer(String sku, CustomerMatch customer) {
            return new Answer(null, null, sku, null, null, null, null, null, List.of(), null, null, null,
                    customer.candidates(), customer.note());
        }

        static Answer noPrice(CustomerMatch customer, String sku) {
            return new Answer(customer.customerName(), customer.status(), sku, null, null, null, null, null,
                    List.of(), null, null, null, List.of(), "No standard price stands behind " + sku + " (none is "
                    + "set for the variant it was drawn on), and there is no customer-specific, list or group price: "
                    + "the quote prices it from the SKU's cost (its floor and suggested price on the quote's price "
                    + "check). The SKU may also be mistyped; say so and suggest checking the code, never a price.");
        }

        static Answer notTheirs(CustomerMatch customer, String sku) {
            return new Answer(customer.customerName(), customer.status(), sku, null, null, null, null, null,
                    List.of(), null, null, null, List.of(), sku + " is not one of this customer's own SKUs: no "
                    + "reference price applies, and it cannot be quoted it. Say so, and suggest checking the code; "
                    + "never say whose SKU it is.");
        }
    }

    /** From {@code minQuantity} on, {@code unitPrice} per piece. */
    record Tier(int minQuantity, BigDecimal unitPrice) {
    }
}
