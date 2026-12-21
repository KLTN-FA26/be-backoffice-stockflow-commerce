package com.stockflow.design.internal.repository;

import com.stockflow.design.api.DesignRevisions;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The design module's answer to {@link DesignRevisions}: one statement over the snapshot and the draft it froze, so
 * asking what a design revises loads neither its document nor its artifacts.
 */
@Component
class DesignRevisionsAdapter implements DesignRevisions {

    private final NamedParameterJdbcTemplate jdbc;

    DesignRevisionsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, UUID> parentsOf(Collection<UUID> snapshotIds) {
        List<UUID> ids = snapshotIds == null ? List.of()
                : snapshotIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> parents = new HashMap<>();
        jdbc.query("""
                SELECT s.id, d.parent_snapshot_id
                  FROM design.design_snapshot s
                  JOIN design.design_draft d ON d.id = s.draft_id
                 WHERE s.id IN (:ids) AND d.parent_snapshot_id IS NOT NULL AND d.parent_snapshot_id <> s.id""",
                Map.of("ids", ids), rs -> {
                    parents.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
                });
        return parents;
    }
}
