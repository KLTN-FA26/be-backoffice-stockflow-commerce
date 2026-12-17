package com.stockflow.design;

import com.stockflow.design.api.DesignRevisions;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.RevisionSkus;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code design :: api DesignRevisions} (ADR-0021; BR-Q31): which approved snapshot each snapshot's design revises. */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class DesignRevisionsIntegrationTest {

    @Autowired DesignRevisions revisions;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    @Test
    @DisplayName("A revision's snapshot maps to its parent's; a snapshot revising nothing, an unknown id and a null are "
            + "absent; empty in, empty out")
    void parentsOf() {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        CustomerSkuRows.Issued revision = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 2);
        CustomerSkuRows.Issued second = RevisionSkus.revise(jdbc, tx, entityManager, customer, revision, 4);

        assertThat(revisions.parentsOf(Arrays.asList(revision.snapshotId(), parent.snapshotId(), second.snapshotId(),
                UUID.randomUUID(), null)))
                .containsOnlyKeys(revision.snapshotId(), second.snapshotId())
                .containsEntry(revision.snapshotId(), parent.snapshotId())
                .containsEntry(second.snapshotId(), revision.snapshotId());
        assertThat(revisions.parentsOf(List.of())).isEmpty();
        assertThat(revisions.parentsOf(null)).isEmpty();
    }
}
