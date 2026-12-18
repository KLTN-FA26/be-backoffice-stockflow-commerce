package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.internal.domain.PricingDeliveryAddress;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The delivery address a pricing request is confirmed to, taken from the customer's address book as it stands at
 * confirmation and kept as a snapshot (quote rework 18/12, HOP-DONG-API §2.5): a later edit of the book entry moves no
 * cost the Accountant entered for it. Read through {@code customer :: api}; the one place the order module turns a book
 * entry into a delivery snapshot, so the quote lane (L2) calls it too instead of its own copy.
 */
@Component
public class DeliveryAddressSnapshots {

    private final CustomerService customers;

    DeliveryAddressSnapshots(CustomerService customers) {
        this.customers = customers;
    }

    /**
     * The customer's SHIPPING address {@code addressId} as a snapshot.
     *
     * @throws BusinessException 400 {@code PRICING_REQUEST_ADDRESS_INVALID} on {@code deliveryAddressId}: not one of the
     *         customer's addresses, not a SHIPPING address, or missing a recipient, a phone, a street, a ward or a
     *         province
     */
    public PricingDeliveryAddress snapshot(UUID customerId, UUID addressId) {
        if (addressId == null) {
            throw invalid("The request names the customer's delivery address");
        }
        CustomerAddressSummary found = customers.listAddresses(customerId, null, true).stream()
                .filter(a -> a.addressId().equals(addressId)).findFirst()
                .orElseThrow(() -> invalid("Address " + addressId + " is not one of the customer's"));
        if (!"SHIPPING".equals(found.type())) {
            throw invalid("The delivery address is a SHIPPING address");
        }
        try {
            return new PricingDeliveryAddress(found.addressId(), found.recipientName(), found.phone(), found.line1(),
                    found.line2(), found.wardCode(), found.wardName(), found.provinceCode(), found.provinceName(),
                    found.countryCode(), found.postalCode(), found.geo());
        } catch (BusinessException incomplete) {
            throw invalid(incomplete.getMessage());
        }
    }

    /** The customer's default SHIPPING address, else none: what a form starts with when nothing was asked. */
    public Optional<UUID> defaultShipping(UUID customerId) {
        return customers.listAddresses(customerId, null, true).stream()
                .filter(a -> "SHIPPING".equals(a.type()) && a.defaultAddress())
                .map(CustomerAddressSummary::addressId).findFirst();
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.PRICING_REQUEST_ADDRESS_INVALID, message,
                List.of(FieldError.of("deliveryAddressId", message)));
    }
}
