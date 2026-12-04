package com.stockflow.order.internal.service;

import com.stockflow.order.api.ContractProgress;
import com.stockflow.order.internal.repository.ContractProgressQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * {@link ContractProgress} by {@link ContractProgressQuery}, one statement per call. Unscoped like the order's own
 * contract card: the caller has already found the order under its own scope, and nothing here says more than the
 * order's page does.
 */
@Service
@Transactional(readOnly = true)
class ContractProgressImpl implements ContractProgress {

    private final ContractProgressQuery query;

    ContractProgressImpl(ContractProgressQuery query) {
        this.query = query;
    }

    @Override
    public Optional<Progress> of(UUID orderId) {
        return orderId == null ? Optional.empty() : query.of(orderId);
    }
}
