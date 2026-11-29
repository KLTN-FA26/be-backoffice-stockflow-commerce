package com.stockflow.customer.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.customer.api.SalesOwnerState;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.customer.internal.domain.CustomerRepository;
import com.stockflow.customer.internal.domain.SalesOwner;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.identity.api.StaffCovers;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@link SalesReach}: the rule of {@link SalesOwnershipService#mayActFor} (BR-S12 strict mode), worked out for every
 * customer at once. The two must never disagree - a list that showed a customer its detail then refused, or hid one
 * the detail would open, is the defect this class exists to prevent - so the rule is read here in the same order and
 * from the same sources: the manager's permission first, then the customer's stored owner, whether that owner still
 * works as a salesperson (ACTIVE, SALES_STAFF: findings C2, C3), and the owner's cover in force.
 *
 * <p>Five statements whatever the number of customers, for a manager too, and none of them crosses a schema: the
 * manager's permission; the owners some customer is ASSIGNED to; the owners {@code userId} covers for; which of those accounts work today;
 * and the owner of every customer that is unowned or belongs to an owner named so far. Nothing is cached (QUYET-DINH
 * A5): a reassignment must take effect on the next request, not when a cache expires.</p>
 */
@Service
@Transactional(readOnly = true)
public class SalesReachService implements SalesReach {

    private final CustomerRepository customers;
    private final SalesStaff salesStaff;
    private final StaffCovers covers;
    private final Clock clock;

    SalesReachService(CustomerRepository customers, SalesStaff salesStaff, StaffCovers covers, Clock clock) {
        this.customers = customers;
        this.salesStaff = salesStaff;
        this.covers = covers;
        this.clock = clock;
    }

    @Override
    public Reach reachOf(UUID userId, LocalDate day) {
        LocalDate on = day != null ? day : BusinessCalendar.date(clock.instant());
        if (userId == null) {
            return new Reach(null, on, false, Set.of(), Set.of(), Set.of());
        }
        // A manager acts for every customer, but still owns or covers the customers assigned to them while they also
        // work as a salesperson (review BN-3): the sets are worked out for them as for anyone, only unowned is left
        // empty, as every customer is theirs to act for anyway.
        boolean everyCustomer = salesStaff.holdsPermission(userId, SalesOwnershipService.MANAGES_OWNERS);
        Set<UUID> owners = customers.assignedOwnerIds();
        Set<UUID> coveredFor = covers.coveredOwners(userId, on);

        // The caller and the owners they cover for are asked about even when no customer named them a moment ago: a
        // customer assigned in between is then still classified by the same rule.
        Set<UUID> accounts = new HashSet<>(owners);
        accounts.addAll(coveredFor);
        accounts.add(userId);
        Set<UUID> working = salesStaff.activeSalesAgentsAmong(accounts);

        Set<UUID> named = new HashSet<>(owners);
        named.removeAll(working);
        named.add(userId);
        coveredFor.stream().filter(working::contains).forEach(named::add);
        Map<UUID, SalesOwner> rows = customers.salesOwnersUnassignedOrOf(named);

        Set<UUID> owned = new HashSet<>();
        Set<UUID> covered = new HashSet<>();
        Set<UUID> unowned = new HashSet<>();
        rows.forEach((customerId, owner) -> {
            if (owner.state() != SalesOwnerState.ASSIGNED || owner.userId() == null
                    || !working.contains(owner.userId())) {
                unowned.add(customerId);
            } else if (owner.userId().equals(userId)) {
                owned.add(customerId);
            } else if (coveredFor.contains(owner.userId())) {
                covered.add(customerId);
            }
            // Otherwise an owner who works and is not covered by userId: not theirs. Only a customer assigned to such
            // an owner between the two reads reaches here.
        });
        return new Reach(userId, on, everyCustomer, owned, covered, everyCustomer ? Set.of() : unowned);
    }
}
