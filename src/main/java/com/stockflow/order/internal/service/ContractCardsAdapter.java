package com.stockflow.order.internal.service;

import com.stockflow.order.api.ContractCards;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * {@link ContractCards} over the contract's own reading ({@link SalesContracts#history}): the card shows what the
 * contract's page shows. An order that does not exist is {@code NOT_FOUND}, as there.
 */
@Component
class ContractCardsAdapter implements ContractCards {

    private final SalesContracts contracts;
    private final com.stockflow.order.internal.domain.OrderAmendments amendments;

    ContractCardsAdapter(SalesContracts contracts, com.stockflow.order.internal.domain.OrderAmendments amendments) {
        this.contracts = contracts;
        this.amendments = amendments;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Card> contract(UUID orderId, UUID contractId) {
        if (orderId == null || contractId == null) {
            return Optional.empty();
        }
        // Unscoped: the card is drawn from an event listener, where no data scope is in force.
        // The latest supplement that reopened this contract names it on the card (design §7.6).
        String amendedBy = amendments.of(orderId).stream().filter(a -> contractId.equals(a.contractId()))
                .reduce((first, second) -> second).map(com.stockflow.order.internal.domain.OrderAmendments.Amendment
                        ::quoteNumber).orElse(null);
        return contracts.historyForSystem(orderId).stream().filter(c -> c.id().equals(contractId)).findFirst()
                .map(view -> card(view, amendedBy));
    }

    private static Card card(SalesContracts.ContractView view, String amendedBy) {
        // A draft that came back after the customer asked for changes reads to them as CHANGES_REQUESTED, as on the portal.
        String status = "DRAFT".equals(view.status()) && view.revision() > 1 ? "CHANGES_REQUESTED" : view.status();
        return new Card(view.id(), view.contractNumber(), view.orderId(), view.orderNumber(), status,
                view.totals() == null ? null : view.totals().totalAmount(),
                view.totals() == null ? null : view.totals().currency(), view.freeSampleRounds(),
                view.paymentPlan() == null ? java.util.List.of() : view.paymentPlan().stream()
                        .map(i -> new Installment(i.seq(), i.name(), i.milestone(), i.amount(), i.percent(),
                                i.dueDays(), i.deliveryBatchSeq())).toList(),
                view.sentAt(), view.signedOn(), view.cancelledAt(), view.version(), amendedBy);
    }
}
