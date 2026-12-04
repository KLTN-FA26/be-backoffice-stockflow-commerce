package com.stockflow.customer.api;

import com.stockflow.common.api.PageResponse;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * THE public API of the customer module — the only package other modules may import.
 *
 * <p>STARTER STUB. Replace the empty body with the module's real use cases. Two rules from
 * {@code docs/adding-a-module.md} §1:</p>
 * <ul>
 *   <li>declare only what other modules actually call — the shortest surface that works;</li>
 *   <li>every parameter and return type is a record or enum declared in THIS package, never a
 *       domain object or JPA entity. {@code ArchitectureTest.theApiPackageLeaksNothingInternal}
 *       and {@code theApiPublishesNoEntities} enforce it.</li>
 * </ul>
 *
 * <p>To finish the module: add a migration, then the entity + repository adapter, then a
 * controller — see {@code docs/adding-a-module.md} §4.</p>
 */
public interface CustomerService {

    /** Retained for caller compatibility; always refuses self-registration under the B2B policy. */
    CustomerRegistration register(RegisterCustomerCommand command);

    Optional<CustomerSummary> findById(UUID customerId);

    /**
     * The full names of these customers, in one query (review of #150: a page of task candidates needs a name per
     * row). Unknown ids are absent; null or empty in, empty out.
     */
    java.util.Map<UUID, String> fullNames(java.util.Collection<UUID> customerIds);

    /**
     * The name and code of these customers, in one query: a page of installments, receipts or orders shows whose each
     * row is without a lookup per row. Unknown ids are absent; null or empty in, empty out.
     */
    java.util.Map<UUID, CustomerLabel> labels(java.util.Collection<UUID> customerIds);

    /**
     * The province of each of these customers' default SHIPPING address (kltn-docs 18: one default per address type),
     * in one query: a page of the customer list tells same-named customers apart without a call per row. A customer
     * with no shipping address, and an unknown id, is absent; null or empty in, empty out. The caller decides whether
     * its user may read addresses ({@code customer-addresses:READ}): this answers for any customer asked about.
     */
    java.util.Map<UUID, String> defaultShippingProvinceNames(java.util.Collection<UUID> customerIds);

    /**
     * A one-line label - "line, ward, province" - of each of these addresses, in one query: a list of quote requests
     * names the delivery address each asks for without a call per row (flow audit 2026-12-03 §3.3). An address deleted
     * since, and an unknown id, is absent; null or empty in, empty out. The caller decides who may read it, as for
     * {@link #defaultShippingProvinceNames}.
     */
    java.util.Map<UUID, String> addressLabels(java.util.Collection<UUID> addressIds);

    Optional<CustomerSummary> findByUserId(UUID userId);

    PageResponse<CustomerSummary> list(ListCustomersQuery query);

    CustomerSummary update(UpdateCustomerCommand command);

    /**
     * @throws com.stockflow.common.error.BusinessException {@code INVALID_CUSTOMER_STATUS_TRANSITION};
     *         {@code VALIDATION_FAILED} when reopening a closed customer without a reason;
     *         {@code CUSTOMER_TAX_CODE_ALREADY_EXISTS} when the code is held by another live customer
     */
    CustomerSummary changeStatus(ChangeCustomerStatusCommand command);

    /** Oldest first. @throws com.stockflow.common.error.BusinessException {@code CUSTOMER_NOT_FOUND} */
    List<CustomerStatusEntry> statusHistory(UUID customerId);

    /** Every change of the customer's company name and tax code, oldest first (decision 2026-10-17). */
    List<CustomerChangeEntry> changeHistory(UUID customerId);

    List<CustomerAddressSummary> listAddresses(UUID customerId, UUID actorUserId, boolean privileged);

    CustomerAddressSummary addAddress(UUID customerId, UUID actorUserId, boolean privileged,
                                      SaveAddressCommand command);

    CustomerAddressSummary updateAddress(UUID customerId, UUID addressId, UUID actorUserId,
                                         boolean privileged, SaveAddressCommand command);

    void deleteAddress(UUID customerId, UUID addressId, UUID actorUserId, boolean privileged);

    CustomerAddressSummary setDefaultAddress(UUID customerId, UUID addressId, UUID actorUserId,
                                             boolean privileged);

    /** Resolves defaults and returns immutable checkout data without exposing internal entities. */
    CheckoutCustomer resolveCheckout(UUID customerId, UUID shippingAddressId, UUID billingAddressId);

    /**
     * {@link #resolveCheckout} for an order whose delivery address was agreed on its quote (shipping fee plan
     * 2026-12-01, VC-8): the shipping address is {@code agreedShipping} as given - never the book's default, so no
     * default shipping address is needed - and the billing address is the one chosen, else the default BILLING one,
     * else the agreed shipping address. The customer must be ACTIVE, as for {@link #resolveCheckout}.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CUSTOMER_NOT_FOUND}; {@code CONFLICT} for a customer
     *         not ACTIVE; {@code ADDRESS_NOT_FOUND} / {@code VALIDATION_FAILED} for a billing address that is not this
     *         customer's BILLING address
     */
    CheckoutCustomer resolveCheckoutWithShipping(UUID customerId, CheckoutCustomer.CheckoutAddress agreedShipping,
                                                 UUID billingAddressId);

    /**
     * The customer's credit (kltn-docs 18 §3, 15 BR-12): the limit and the days to pay after delivery; no credit when
     * none was set (SCRUM-427). Since 4B-10 nothing about payment terms: a contract's plan says how the customer pays.
     *
     * @throws com.stockflow.common.error.BusinessException {@code CUSTOMER_NOT_FOUND}
     */
    CreditTerms creditTerms(UUID customerId);

    /**
     * {@link #creditTerms}, with the customer row locked for the rest of the caller's transaction: two contracts of one
     * customer signed at once are checked against the limit one after the other, never on the same exposure (kltn-docs
     * 15 BR-10, BR-11).
     */
    CreditTerms lockCreditTerms(UUID customerId);

    /**
     * Set the credit; whoever approves credit only (18 BR-02), recorded with who and when.
     *
     * <p>Terms that already exist are changed only against the version the caller read
     * ({@link SaveCreditTermsCommand#expectedVersion()}); only the first set may omit it.</p>
     *
     * @throws com.stockflow.common.error.BusinessException {@code CREDIT_PROFILE_INVALID},
     *         {@code CUSTOMER_NOT_FOUND}, {@code VALIDATION_FAILED} (field {@code expectedVersion}) when the
     *         customer has terms and no version was sent, {@code OPTIMISTIC_LOCK} when they changed since read
     */
    CreditTerms saveCreditTerms(SaveCreditTermsCommand command);
}
