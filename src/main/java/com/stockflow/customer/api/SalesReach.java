package com.stockflow.customer.api;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * The customers a staff member acts for, as sets (role screens §B5): {@link SalesOwnership#mayActFor} answered for
 * every customer at once, for the lists and work queues that show "my customers" or must hide the others'.
 *
 * <p>Asking {@code mayActFor} row by row would cost statements per row and cannot become a {@code WHERE} clause; this
 * answers in a fixed number of statements, and a caller filters with {@code customer_id = ANY(:ids)} in its own schema
 * (no cross-schema join, ADR-0007).</p>
 */
public interface SalesReach {

    /**
     * The customers {@code userId} acts for on {@code day} (BR-S12 strict mode, read as sets); today's business date
     * for a null day. At most 5 statements, never cached: a cached reach would let a former owner keep reading after a
     * reassignment (QUYET-DINH A5). Joins the caller's transaction.
     */
    Reach reachOf(UUID userId, LocalDate day);

    /**
     * Whom a staff member acts for. The three sets are disjoint and hold existing customers only.
     *
     * @param userId        who asked; null for nobody, who acts for no customer
     * @param day           the business day it was worked out for
     * @param everyCustomer a holder of {@code customer-sales-owners:UPDATE} (a Sales Manager, an administrator), who
     *                      acts for every customer; {@code unowned} is then empty, as listing every customer would be
     *                      pointless, but {@code owned} and {@code covered} are still filled: a manager who is also
     *                      a working salesperson, owning or covering customers, has a "mine" like any other (QUYET-DINH
     *                      B4, B7; review BN-3)
     * @param owned         the customers ASSIGNED to {@code userId} while {@code userId} is an active Sales agent
     * @param covered       the customers ASSIGNED to an active Sales agent whose cover in force names {@code userId}
     * @param unowned       the customers with no working owner: not ASSIGNED, or ASSIGNED to an owner who is no
     *                      longer an active Sales agent - anyone may act for them (BR-S12)
     */
    record Reach(UUID userId, LocalDate day, boolean everyCustomer,
                 Set<UUID> owned, Set<UUID> covered, Set<UUID> unowned) {

        public Reach {
            owned = owned == null ? Set.of() : Set.copyOf(owned);
            covered = covered == null ? Set.of() : Set.copyOf(covered);
            unowned = unowned == null ? Set.of() : Set.copyOf(unowned);
            if (everyCustomer && !unowned.isEmpty()) {
                throw new IllegalArgumentException("A reach over every customer lists no unowned customer");
            }
        }

        /**
         * owned ∪ covered — "mine" of every work queue and filter (QUYET-DINH B4): the customers this person answers
         * for today, not those anyone may pick up. The same for a manager ({@link #everyCustomer}): one who owns or
         * covers no customer answers for none in particular, and gets an empty set; one who also works as a
         * salesperson gets their own customers (B7: holding several roles shows every item).
         */
        public Set<UUID> responsible() {
            return union(owned, covered, Set.of());
        }

        /**
         * owned ∪ covered ∪ unowned. Not every customer a manager acts for when {@link #everyCustomer}: ask that first,
         * as every list does.
         */
        public Set<UUID> actingFor() {
            return union(owned, covered, unowned);
        }

        /**
         * Exactly {@code SalesOwnership.mayActFor(userId, customerId, day)} for an existing customer, without a
         * statement; false for null, as there.
         */
        public boolean mayActFor(UUID customerId) {
            if (customerId == null) {
                return false;
            }
            return everyCustomer
                    || owned.contains(customerId) || covered.contains(customerId) || unowned.contains(customerId);
        }

        private static Set<UUID> union(Set<UUID> first, Set<UUID> second, Set<UUID> third) {
            Set<UUID> all = new HashSet<>(first.size() + second.size() + third.size());
            all.addAll(first);
            all.addAll(second);
            all.addAll(third);
            return Set.copyOf(all);
        }
    }
}
