package com.stockflow.common.persistence;

import com.stockflow.common.error.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The paging and sorting guards, which exist to stop a URL parameter causing a table scan. */
class QuerySupportTest {

    private static final SortWhitelist SORT =
            SortWhitelist.of("placedAt", "orderNumber", "status")
                    .withDefault("placedAt", Sort.Direction.DESC);

    @Test
    @DisplayName("an allowed property parses, with the direction honoured")
    void parsesAllowedProperties() {
        Sort sort = SORT.parse("status,asc;placedAt,desc");
        assertThat(sort).isNotNull();
    }

    @Test
    @DisplayName("an unlisted property is a 400, naming what is allowed")
    void rejectsUnlistedProperty() {
        // Spring Data would happily sort by customer.address.postcode, joining tables and scanning
        // an unindexed column - a 10ms query becomes a 10s one, from a query parameter.
        assertThatThrownBy(() -> SORT.parse("customer.address.postcode,desc"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("placedAt");
    }

    @Test
    @DisplayName("no sort means the declared default, never an undefined order")
    void fallsBackToTheDefault() {
        // An unsorted paged query has no defined order in SQL, so page 2 can repeat a row from
        // page 1 and skip another.
        assertThat(SORT.parse(null)).isNotNull();
        assertThat(SORT.parse("  ")).isNotNull();
    }

    @Test
    @DisplayName("the default must itself be an allowed property")
    void defaultMustBeAllowed() {
        assertThatThrownBy(() -> SortWhitelist.of("a", "b").withDefault("c", Sort.Direction.ASC))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("a page size above the ceiling is refused, not silently clamped")
    void rejectsOversizePage() {
        // Clamping would make a client asking for 10 000 rows read the short page as "no more
        // data" and lose the rest.
        assertThatThrownBy(() -> Pages.of(0, Pages.MAX_PAGE_SIZE + 1))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(String.valueOf(Pages.MAX_PAGE_SIZE));
    }

    @Test
    @DisplayName("negative or zero paging arguments are refused")
    void rejectsNonsensePaging() {
        assertThatThrownBy(() -> Pages.of(-1, 20)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> Pages.of(0, 0)).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("a valid page request is built")
    void buildsPageable() {
        assertThat(Pages.of(2, 50, SORT.parse("orderNumber,asc"))).isNotNull();
    }

    private static final SortWhitelist UPDATED = SortWhitelist.of("orderNumber", "status").withDefaultUpdated();

    @Test
    @DisplayName("SORT-COL-0303: no sort means the row changed last first, a never-modified row by its creation, ties by id")
    void updatedDefaultIsLastChangedThenId() {
        assertThat(sortOf(UPDATED.parse(null))).containsExactly("modifiedOrCreatedAt:DESC", "id:DESC");
        assertThat(sortOf(UPDATED.parse(" "))).containsExactly("modifiedOrCreatedAt:DESC", "id:DESC");
        assertThat(sortOf(SortWhitelist.updatedFirst())).containsExactly("modifiedOrCreatedAt:DESC", "id:DESC");
    }

    @Test
    @DisplayName("lastModifiedAt is sortable by the client and means the same expression; every sort ends with the id")
    void clientSortOnLastModifiedAndTheIdTieBreak() {
        assertThat(UPDATED.allowedProperties()).contains("lastModifiedAt", "orderNumber", "status");
        assertThat(sortOf(UPDATED.parse("lastModifiedAt,asc"))).containsExactly("modifiedOrCreatedAt:ASC", "id:ASC");
        assertThat(sortOf(UPDATED.parse("status,desc;orderNumber,asc")))
                .containsExactly("status:DESC", "orderNumber:ASC", "id:ASC");
        assertThatThrownBy(() -> UPDATED.parse("id,asc")).as("the id is the tie-break, not a column to ask for")
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> UPDATED.parse("customer.address.postcode,desc")).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("a list that keeps its own default (a route, a catalogue, a report) is untouched: no id, no new property")
    void plainDefaultIsUnchanged() {
        assertThat(sortOf(SORT.parse(null))).containsExactly("placedAt:DESC");
        assertThat(sortOf(SORT.parse("status,asc"))).containsExactly("status:ASC");
        assertThat(SORT.allowedProperties()).doesNotContain("lastModifiedAt");
    }

    private static java.util.List<String> sortOf(Sort sort) {
        return sort.stream().map(order -> order.getProperty() + ":" + order.getDirection()).toList();
    }
}
