package com.stockflow.design.spi;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The plate sets of customers' SKUs (KE-HOACH 3.11.3, 3.11.4; ADR-0021), kept in {@code order}, which {@code design}
 * must not depend on. The design approval asks what the Production Coordinator may choose for a design's plates
 * ({@link #optionsFor}), then writes the choice in its own transaction ({@link #record}), right after the SKU is
 * issued: a SKU is born with its plate set, with no moment where it has none.
 *
 * <p>Lock order (KE-HOACH 5.2): the approval's own locks first (the design's draft row), then, inside {@link #record},
 * the advisory locks {@code plate-set:<sku>} of the new SKU and of the parent SKU (sorted), then the parent's set rows
 * {@code FOR UPDATE}. {@code order} never calls back into {@code design} while holding them.</p>
 */
public interface PlateSets {

    /** The Production Coordinator's choice (LUONG-NGHIEP-VU 4.1). */
    enum Choice {
        /** New plates: the listed price of one plate times the plates. */
        NEW,
        /** The parent SKU's set, while it can be used; no cost. */
        REUSE_PARENT,
        /** Part of the plates made again, only those paid for; the rest are the parent's set, which is in use. */
        PARTIAL,
        /** The one choice of a method whose plates are made for every run, and paid for every run. */
        PER_RUN
    }

    /**
     * What the approval screen offers ({@code GET /designs/{id}/plate-options}).
     *
     * @param parent  the parent SKU and its set; null for a design that revises nothing
     * @param refused each choice not offered with its reason code (see {@code PlateOptions} of {@code order})
     * @param unitPrice the listed price of ONE plate for the design's method and print product type, whole dong; null
     *                  when the list has none - the design is approved all the same and its plates priced later
     */
    record Options(Method method, Parent parent, List<Choice> allowed, Map<Choice, String> refused,
                   BigDecimal unitPrice) {

        public Options {
            allowed = List.copyOf(allowed);
            refused = Map.copyOf(refused);
        }

        public boolean allows(Choice choice) {
            return allowed.contains(choice);
        }
    }

    /** The design's print method; {@code plateReuse} {@code REUSABLE} or {@code PER_RUN}. */
    record Method(String code, String plateReuse) {
    }

    /** The parent SKU of a revision; {@code plateSet} null when it has no set. */
    record Parent(String sku, ParentSet plateSet) {
    }

    /**
     * The parent SKU's set the choices build on: its most recently used set in use, else the one not made.
     *
     * @param holderName the workshop keeping it; null while not made, or made for every run
     * @param keepUntil  null when nothing limits it by days
     * @param cost       whole dong: what making it cost, or every run's plates; null while it has no price
     */
    record ParentSet(UUID id, String status, boolean expired, String holderName, LocalDate lastUsedOn,
                     long unitsPrinted, LocalDate keepUntil, BigDecimal cost) {
    }

    /**
     * The design's choice, as the approval writes it. It carries no money: {@code order} prices the plates from the Sales
     * Manager's price list, so the coordinator says how many are made and never what they cost.
     *
     * @param customerSkuId    the SKU just issued
     * @param snapshotId       the approved snapshot it was issued from
     * @param methodCode       the snapshot's print method
     * @param plateCount       the plates the snapshot confirms
     * @param parentSnapshotId the snapshot the design revises; null for a new design
     * @param partialPlates    PARTIAL: the plates made again; null for {@code plateCount}
     * @param by               the coordinator approving
     */
    record RecordPlates(UUID customerSkuId, String sku, UUID snapshotId, String methodCode, int plateCount,
                        UUID parentSnapshotId, Choice choice, Integer partialPlates, UUID by) {
    }

    /**
     * What may be chosen for a design of {@code methodCode} revising {@code parentSnapshotId} (null: a new design),
     * drawn on the variant {@code sourceVariantId}, whose print product type may have a plate price of its own. Read
     * without a lock.
     */
    Options optionsFor(String methodCode, UUID parentSnapshotId, UUID sourceVariantId);

    /**
     * Writes the choice for the SKU just issued, in the caller's transaction.
     *
     * @return the set the SKU prints with (for REUSE_PARENT, the parent's set the options named)
     * @throws com.stockflow.common.error.BusinessException {@code PLATE_CHOICE_REQUIRED} with no choice;
     *         {@code PLATE_CHOICE_NOT_ALLOWED} for a choice not offered now; {@code PLATE_SET_INVALID} for a number of
     *         partial plates out of range
     */
    UUID record(RecordPlates command);
}
