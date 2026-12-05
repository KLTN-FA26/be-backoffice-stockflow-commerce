package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.order.internal.domain.CustomerContractRow;
import com.stockflow.order.internal.domain.SalesContractStatus;
import com.stockflow.order.internal.repository.CustomerContractQuery;
import com.stockflow.payment.api.InstallmentProgress;
import com.stockflow.payment.api.PaymentService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * A projection keeps the portal table independent of the aggregate's schedule, revisions and payment plan reads.
 * Visibility and the CHANGES_REQUESTED alias mirror SalesContractService's portalContract and portalCopy.
 */
@Service
@Transactional(readOnly = true)
public class CustomerContractListService {

    private final CustomerContractQuery query;
    private final PaymentService payments;

    public CustomerContractListService(CustomerContractQuery query, PaymentService payments) {
        this.payments = payments;
        this.query = query;
    }

    /** Fixed newest-created ordering with an id tiebreaker prevents rows drifting between otherwise tied pages. */
    public PageResponse<CustomerContractRow> list(UUID customerId, int page, int size, List<String> statuses, String search) {
        var pageable = Pages.of(page, size);
        List<String> filters = new ArrayList<>();
        if (statuses != null) {
            for (String raw : statuses) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                for (String value : raw.split(",")) {
                    String name = value.trim().toUpperCase(Locale.ROOT);
                    if (name.isEmpty()) {
                        continue;
                    }
                    if (!"CHANGES_REQUESTED".equals(name)) {
                        try {
                            SalesContractStatus.valueOf(name);
                        } catch (IllegalArgumentException unknown) {
                            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "Unknown contract status");
                        }
                    }
                    filters.add(name);
                }
            }
        }
        var contracts = query.list(customerId, pageable, filters, search == null ? null : search.strip());
        var progress = payments.installmentProgress(contracts.items().stream()
                .map(CustomerContractRow::orderId).distinct().toList());
        return contracts.map(row -> {
            var paid = progress.getOrDefault(row.orderId(), InstallmentProgress.EMPTY);
            return new CustomerContractRow(row.id(), row.contractNumber(), row.status(), row.orderId(),
                    row.orderNumber(), row.sentAt(), row.signedAt(), row.totalValue(), paid.installmentsPaid(),
                    paid.installmentsTotal(), paid.nextDueDate(), paid.nextDueAmount());
        });
    }
}
