package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.CostRequest;
import com.stockflow.order.internal.entity.CostRequestJpaEntity;
import com.stockflow.order.internal.entity.CostRequestSourceJpaEntity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** The pricing request tables to the pure {@link CostRequest} and back (ADR-0021). */
public final class CostRequestPersistenceMapper {

    private CostRequestPersistenceMapper() {
    }

    public static CostRequest toDomain(CostRequestJpaEntity row, Collection<CostRequestSourceJpaEntity> sources) {
        List<CostRequest.Source> read = sources.stream()
                .filter(s -> s.getCostRequestId().equals(row.getId()))
                .map(CostRequestPersistenceMapper::toDomain).toList();
        CostRequest.RevisionOf revisionOf = row.getRevisionOfCustomerSkuId() == null ? null
                : new CostRequest.RevisionOf(row.getRevisionOfCustomerSkuId(), row.getRevisionOfSku());
        return new CostRequest(row.getId(), new CostRequest.SkuFacts(row.getCustomerSkuId(), row.getSku(),
                row.getCustomerId()), CostRequest.Status.valueOf(row.getStatus()), row.getOpenedAt(), row.getDueAt(),
                row.getRemindedAt(), row.getOverdueNotifiedAt(), row.getFulfilledBySheetId(), row.getFulfilledAt(),
                row.getCancelledAt(), row.getCancelKind() == null ? null
                        : CostRequest.CancelKind.valueOf(row.getCancelKind()), row.getCancelReason(), revisionOf,
                read, row.getVersion());
    }

    static CostRequest.Source toDomain(CostRequestSourceJpaEntity row) {
        return new CostRequest.Source(row.getId(), CostRequest.SourceKind.valueOf(row.getKind()),
                row.getQuoteRequestId(), row.getQuoteId(), row.getCartons(), row.getRequestedBy(),
                row.getRequestedAt(), row.getWithdrawnAt(), row.getVersion());
    }

    /**
     * A new request's row as it opens - OPEN, nothing sent, priced or cancelled yet ({@code tg_cost_request_check}
     * takes no other insert). What happened to it in the same transaction is {@link #apply}'d after the insert; its
     * sources are {@link #sourceRows}.
     */
    public static CostRequestJpaEntity toNewRow(CostRequest request) {
        return new CostRequestJpaEntity(request.id(), request.sku().customerSkuId(), request.sku().sku(),
                request.sku().customerId(), CostRequest.Status.OPEN.name(), request.openedAt(), request.dueAt(),
                request.revisionOf() == null ? null : request.revisionOf().customerSkuId(),
                request.revisionOf() == null ? null : request.revisionOf().sku());
    }

    /** The request's status and moments onto its row. */
    public static void apply(CostRequest request, CostRequestJpaEntity row) {
        row.apply(request.status().name(), request.remindedAt(), request.overdueNotifiedAt(),
                request.fulfilledBySheetId(), request.fulfilledAt(), request.cancelledAt(),
                request.cancelKind() == null ? null : request.cancelKind().name(), request.cancelReason());
    }

    /**
     * The request's sources onto {@code stored} (its rows as read): the rows changed in place, and a new row for each
     * source not stored yet - returned, for the caller to insert.
     */
    public static List<CostRequestSourceJpaEntity> sourceRows(CostRequest request,
                                                              Collection<CostRequestSourceJpaEntity> stored) {
        Map<java.util.UUID, CostRequestSourceJpaEntity> byId = stored.stream()
                .collect(Collectors.toMap(CostRequestSourceJpaEntity::getId, Function.identity()));
        List<CostRequestSourceJpaEntity> added = new ArrayList<>();
        for (CostRequest.Source source : request.sources()) {
            CostRequestSourceJpaEntity row = byId.get(source.id());
            if (row == null) {
                row = new CostRequestSourceJpaEntity(source.id(), request.id(), source.kind().name(),
                        source.quoteRequestId(), source.quoteId(), source.cartons(), source.requestedBy(),
                        source.requestedAt());
                added.add(row);
            }
            row.apply(source.cartons(), source.quoteId(), source.withdrawnAt());
        }
        return added;
    }
}
