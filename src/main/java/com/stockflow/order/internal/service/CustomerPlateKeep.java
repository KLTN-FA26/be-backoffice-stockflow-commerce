package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * "Khuôn lưu đến dd/mm/yyyy" on the customer's SKU page and reorder screen (LUONG-NGHIEP-VU 4.4, 6; THIET-KE k.8;
 * B3.4): the last day the plates of the customer's own SKU are surely kept, after which a remake is charged to the
 * customer (4.3, 4.5). A day only: never a cost, a keeper or a state the customer is not shown.
 *
 * <p>The day is {@link PlateFees#keptUntil} (decision of 19/12/2026): the earliest keep-until day among the sets the
 * SKU prints with - the same day the back office's quote screen shows Sales. A day already past is still the day the
 * plates were kept until. Nothing to show - empty - for plates made for every run, not made yet, retired, worn by use,
 * or kept without a time limit.</p>
 */
@Service
public class CustomerPlateKeep {

    private final PlateFees plateSets;
    private final CustomerSkus customerSkus;
    private final CustomerService customers;

    CustomerPlateKeep(PlateFees plateSets, CustomerSkus customerSkus, CustomerService customers) {
        this.plateSets = plateSets;
        this.customerSkus = customerSkus;
        this.customers = customers;
    }

    /**
     * The last day the plates of {@code sku} are kept, for the portal customer {@code user}.
     *
     * @throws BusinessException 403 {@code FORBIDDEN} for a back-office reader; 404 {@code CUSTOMER_SKU_NOT_FOUND} for a
     *         SKU that is not the caller's customer's own (another customer's, a catalogue SKU, none)
     */
    @Transactional(readOnly = true)
    public Optional<LocalDate> keepUntil(CurrentUser user, String sku) {
        Objects.requireNonNull(user, "user");
        if (!user.isPortalCustomer()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "A customer reads the plates of their own SKUs");
        }
        UUID own = customers.findByUserId(user.userId()).map(CustomerSummary::customerId)
                .orElseThrow(() -> notFound(sku));
        if (sku == null || !own.equals(customerSkus.ownerOf(sku).orElse(null))) {
            throw notFound(sku);
        }
        return Optional.ofNullable(plateSets.keptUntil(List.of(sku)).get(sku));
    }

    private static BusinessException notFound(String sku) {
        return new BusinessException(ErrorCode.CUSTOMER_SKU_NOT_FOUND, "Customer SKU " + sku + " not found");
    }
}
