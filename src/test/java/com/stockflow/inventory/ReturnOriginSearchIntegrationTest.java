package com.stockflow.inventory;

import com.stockflow.inventory.internal.repository.ReturnOriginSearch;
import com.stockflow.inventory.internal.repository.ReturnOriginSearch.QuarantinedReturn;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-05: the ledger reads of {@link ReturnOriginSearch} run as SQL on the real schema. Mocked services never run them,
 * and a clause glued to the lateral's alias (") eWHERE") answered the quarantine's list with a 500 once deployed.
 * Whatever rows the database holds, each read parses and runs, and a carton in quarantine is under one receipt only.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class ReturnOriginSearchIntegrationTest {

    @Autowired ReturnOriginSearch search;

    @Test
    @DisplayName("the quarantine's list of returns runs, unfiltered and narrowed to warehouses, one row per carton")
    void quarantinedReturnsRun() {
        List<QuarantinedReturn> all = search.quarantinedReturns(null, null);
        assertThat(all).allSatisfy(carton -> assertThat(carton.entry().returnReceiptId()).isNotNull());
        assertThat(all.stream().map(QuarantinedReturn::stockPackageId).distinct()).hasSize(all.size());
        assertThat(search.quarantinedReturns(Set.of("HCM", "HN"), "HCM"))
                .allSatisfy(carton -> assertThat(carton.locationCode()).startsWith("HCM-"));
    }

    @Test
    @DisplayName("a carton and a putaway task the ledger knows nothing of have no return")
    void unknownCartonAndTaskHaveNoReturn() {
        assertThat(search.currentReturnOf(UUID.randomUUID())).isEmpty();
        assertThat(search.ofPutawayTasks(Map.of(UUID.randomUUID(), "NO-SUCH-LPN", UUID.randomUUID(), "NONE-2")))
                .isEmpty();
        assertThat(search.ofPutawayTasks(Map.of())).isEmpty();
    }
}
