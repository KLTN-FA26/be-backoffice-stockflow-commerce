package com.stockflow.product.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.stockflow.product.api.ProductStatus.DISCONTINUED;
import static com.stockflow.product.api.ProductStatus.DRAFT;
import static com.stockflow.product.api.ProductStatus.PUBLISHED;
import static com.stockflow.product.api.ProductStatus.UNPUBLISHED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The whole transition table, every ordered pair of the four statuses (16 cases), written out so that adding a status
 * or an edge fails here until the table is revisited (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới).
 */
class ProductStatusTest {

    private static final Map<ProductStatus, Set<ProductStatus>> ALLOWED = new EnumMap<>(ProductStatus.class);

    static {
        ALLOWED.put(DRAFT, EnumSet.of(PUBLISHED, DISCONTINUED));
        ALLOWED.put(PUBLISHED, EnumSet.of(UNPUBLISHED, DISCONTINUED));
        ALLOWED.put(UNPUBLISHED, EnumSet.of(PUBLISHED, DISCONTINUED));
        ALLOWED.put(DISCONTINUED, EnumSet.noneOf(ProductStatus.class));
    }

    @Test
    @DisplayName("there are four statuses, and the table below covers each")
    void fourStatuses() {
        assertThat(ProductStatus.values()).containsExactlyInAnyOrder(DRAFT, PUBLISHED, UNPUBLISHED, DISCONTINUED);
        assertThat(ALLOWED.keySet()).containsExactlyInAnyOrder(ProductStatus.values());
    }

    @Test
    @DisplayName("canTransitionTo answers exactly the table, for all 16 pairs")
    void everyPair() {
        for (ProductStatus from : ProductStatus.values()) {
            for (ProductStatus to : ProductStatus.values()) {
                assertThat(from.canTransitionTo(to))
                        .as("%s -> %s", from, to)
                        .isEqualTo(ALLOWED.get(from).contains(to));
            }
        }
    }

    @Test
    @DisplayName("nothing leaves DISCONTINUED, and no status moves to itself")
    void terminalAndNoSelfLoops() {
        for (ProductStatus status : ProductStatus.values()) {
            assertThat(status.canTransitionTo(status)).as("%s -> itself", status).isFalse();
            assertThat(DISCONTINUED.canTransitionTo(status)).isFalse();
        }
    }

    @Test
    @DisplayName("UNPUBLISHED never goes back to DRAFT: a product once published stays out of the draft")
    void unpublishedNeverDraft() {
        assertThat(UNPUBLISHED.canTransitionTo(DRAFT)).isFalse();
        assertThat(PUBLISHED.canTransitionTo(DRAFT)).isFalse();
    }
}
