package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerPrintTerms;
import com.stockflow.order.internal.domain.ProducerRepository;
import com.stockflow.order.internal.repository.ProducerSearch;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The producer catalogue (4A-1, kltn-docs 17 §4.3): the Production Coordinator registers producers, edits them, and
 * takes one out of use (INACTIVE) - never deletes it, as production orders name it. It also says which print methods
 * each producer can do (task 3.5): the methods are {@code product}'s, read through {@code product :: api}.
 */
@Service
@Transactional
public class ProducerService {

    private static final Logger log = LoggerFactory.getLogger(ProducerService.class);
    private static final SortWhitelist SORT = SortWhitelist.of("name", "code", "standardLeadDays", "createdAt")
            .withDefaultUpdated();

    private final ProducerRepository producers;
    private final ProducerSearch search;
    private final PrintMethods printMethods;

    ProducerService(ProducerRepository producers, ProducerSearch search, PrintMethods printMethods) {
        this.producers = producers;
        this.search = search;
        this.printMethods = printMethods;
    }

    /** A producer declaring no print method: it takes every one. Audited here too: the call below is not proxied. */
    @Auditable(action = AuditAction.CREATE, resourceType = "producer", resourceId = "#result?.id()")
    public Producer register(String code, Producer.Details details) {
        return register(code, details, null);
    }

    /**
     * @param printMethodIds the print methods it can do, each ACTIVE; null or empty for none declared (every method)
     * @throws BusinessException {@code PRODUCER_CODE_TAKEN}; {@code VALIDATION_FAILED} ({@link Producer#register});
     *         {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "producer", resourceId = "#result?.id()")
    public Producer register(String code, Producer.Details details, Set<UUID> printMethodIds) {
        return register(code, details, printMethodIds, null);
    }

    /**
     * @param printMethodIds the print methods it can do, each ACTIVE, stating nothing for them; null or empty for none
     *                       declared (every method). Ignored when {@code printMethods} is given
     * @param printMethods   the print methods it can do with the minimum and lead time it states for each (null terms:
     *                       nothing stated), each ACTIVE; null to use {@code printMethodIds}
     * @throws BusinessException {@code PRODUCER_CODE_TAKEN}; {@code VALIDATION_FAILED}; {@code PRINT_METHOD_NOT_FOUND};
     *         {@code PRINT_METHOD_INACTIVE}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "producer", resourceId = "#result?.id()")
    public Producer register(String code, Producer.Details details, Set<UUID> printMethodIds,
                             Map<UUID, ProducerPrintTerms> printMethods) {
        return register(code, details, printMethodIds, printMethods, null, null, null);
    }

    /**
     * Quote rework 18/12 (HOP-DONG-API §9): with the address goods are collected from, which a route needs - a
     * producer without one is not routable ({@link Producer#routable()}) - and, since 19/12, the point Goong gave it.
     * Required on the HTTP body; the service overloads without them stay for fixtures registering producers no route
     * names.
     *
     * @param address   where goods are collected; null leaves it unset (and the point with it)
     * @param latitude  the address's point, with {@code longitude} or neither ({@link Producer#changeAddress})
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "producer", resourceId = "#result?.id()")
    public Producer register(String code, Producer.Details details, Set<UUID> printMethodIds,
                             Map<UUID, ProducerPrintTerms> printMethods, String address, BigDecimal latitude,
                             BigDecimal longitude) {
        Producer producer = Producer.register(code, details);
        if (address != null) {
            producer.changeAddress(address, latitude, longitude);
        }
        declare(producer, printMethodIds, printMethods);
        if (producers.codeTaken(producer.code())) {
            throw codeTaken(producer.code());
        }
        try {
            Producer saved = producers.save(producer);
            log.info("Producer {} registered ({}, {} days)", saved.code(), saved.channel(), saved.standardLeadDays());
            return saved;
        } catch (DataIntegrityViolationException raced) {
            // uk_producer_code: registered by someone else since the check.
            throw codeTaken(producer.code());
        }
    }

    /**
     * New details and status of a producer read at {@code version}.
     *
     * @param printMethodIds the print methods it can do from now on; null keeps those declared, empty declares none
     * @throws BusinessException {@code PRODUCER_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code VALIDATION_FAILED};
     *         {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "producer", resourceId = "#id")
    public Producer update(UUID id, long version, Producer.Details details, Producer.Status status,
                           Set<UUID> printMethodIds) {
        return update(id, version, details, status, printMethodIds, null);
    }

    /**
     * New details and status of a producer read at {@code version}.
     *
     * @param printMethodIds the print methods it can do from now on, keeping what it states for those it keeps; null
     *                       keeps those declared, empty declares none. Ignored when {@code printMethods} is given
     * @param printMethods   the print methods it can do from now on with what it states for each, replacing methods
     *                       and figures whole; null to use {@code printMethodIds}
     * @throws BusinessException {@code PRODUCER_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code VALIDATION_FAILED};
     *         {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "producer", resourceId = "#id")
    public Producer update(UUID id, long version, Producer.Details details, Producer.Status status,
                           Set<UUID> printMethodIds, Map<UUID, ProducerPrintTerms> printMethods) {
        return update(id, version, details, status, printMethodIds, printMethods, null, null, null);
    }

    /**
     * Quote rework 18/12 (HOP-DONG-API §9): an edit carrying the producer's address and, since 19/12, its point.
     *
     * @param address  where goods are collected; null keeps the one recorded, and its point
     * @param latitude the new address's point, with {@code longitude} or neither ({@link Producer#changeAddress})
     */
    public Producer update(UUID id, long version, Producer.Details details, Producer.Status status,
                           Set<UUID> printMethodIds, Map<UUID, ProducerPrintTerms> printMethods, String address,
                           BigDecimal latitude, BigDecimal longitude) {
        Producer producer = find(id);
        if (producer.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Producer %s changed since it was read".formatted(producer.code()));
        }
        producer.edit(details);
        if (address != null) {
            producer.changeAddress(address, latitude, longitude);
        }
        if (status != null) {
            producer.changeStatus(status);
        }
        declare(producer, printMethodIds, printMethods);
        return producers.save(producer);
    }

    /**
     * The print methods the producers declare, by id, for showing them by code and name: one read for a whole page.
     * A method is shown whatever its status, so one switched off since it was declared is still seen.
     */
    @Transactional(readOnly = true)
    public Map<UUID, PrintMethodSummary> printMethodsOf(Collection<Producer> shown) {
        Set<UUID> ids = shown.stream().flatMap(p -> p.printMethodIds().stream()).collect(Collectors.toSet());
        return ids.isEmpty() ? Map.of() : printMethods.methodsById(ids);
    }

    /**
     * A method newly declared must exist and be ACTIVE: a producer is not told to take designs of a method nobody may
     * choose. One it declared before may stay after it was switched off - sending the set back unchanged with an edit
     * of the name must not fail on a decision the coordinator did not make now.
     */
    private void declare(Producer producer, Set<UUID> printMethodIds, Map<UUID, ProducerPrintTerms> printMethods) {
        if (printMethods != null) {
            requireDeclarable(producer, printMethods.keySet());
            producer.declarePrintMethods(printMethods);
        } else if (printMethodIds != null) {
            requireDeclarable(producer, printMethodIds);
            producer.declarePrintMethods(printMethodIds);
        }
    }

    private void requireDeclarable(Producer producer, Set<UUID> printMethodIds) {
        Set<UUID> added = printMethodIds.stream().filter(id -> id != null && !producer.printMethodIds().contains(id))
                .collect(Collectors.toSet());
        Map<UUID, PrintMethodSummary> found = added.isEmpty() ? Map.of() : printMethods.methodsById(added);
        List<UUID> unknown = added.stream().filter(id -> !found.containsKey(id)).sorted().toList();
        if (!unknown.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND, "No print method " + unknown);
        }
        List<String> inactive = found.values().stream().filter(m -> !m.active()).map(PrintMethodSummary::code)
                .sorted().toList();
        if (!inactive.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_INACTIVE, "A producer declares only active print "
                    + "methods: " + inactive);
        }
    }

    @Transactional(readOnly = true)
    public Producer get(UUID id) {
        return find(id);
    }

    @Transactional(readOnly = true)
    public PageResponse<Producer> list(String query, Producer.Status status, int page, int size, String sort) {
        return Pages.toResponse(search.search(query, status, Pages.of(page, size, SORT.parse(sort))));
    }

    private Producer find(UUID id) {
        return producers.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.PRODUCER_NOT_FOUND,
                "No producer " + id));
    }

    private static BusinessException codeTaken(String code) {
        return new BusinessException(ErrorCode.PRODUCER_CODE_TAKEN, "A producer has code %s already".formatted(code));
    }
}
