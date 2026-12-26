package com.stockflow.design.internal.repository;

import java.sql.Array;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The facts of the coordinator's print summary of a project (design-3d-print task 3.8), one statement per kind of fact
 * whatever the number of designs: the designs themselves (with their flag count and file roles worked out in SQL, so no
 * document or flag list is loaded), their latest snapshots, and their source-file counts.
 */
@Component
public class ProjectPrintSummaryQuery {

    /**
     * A design's own columns. {@code review_flags} is a JSON array since the leveled preflight; anything else counts
     * as no flag rather than failing the read.
     */
    private static final String DESIGNS = """
            SELECT d.id, d.name, d.status, d.template_id, d.print_method_code, d.print_layout, d.counted_colours,
                   CASE WHEN jsonb_typeof(d.review_flags) = 'array' THEN jsonb_array_length(d.review_flags) ELSE 0 END
                       AS flags,
                   ARRAY(SELECT jsonb_object_keys(d.current_artifacts) ORDER BY 1) AS roles
              FROM design.design_draft d
             WHERE d.project_id = :project AND d.status <> 'ARCHIVED'
             ORDER BY d.created_at, d.id""";

    private static final String SNAPSHOTS = """
            SELECT DISTINCT ON (s.draft_id) s.draft_id, s.print_method_code, s.print_layout, s.colour_count,
                   s.plate_count
              FROM design.design_snapshot s
              JOIN design.design_draft d ON d.id = s.draft_id
             WHERE d.project_id = :project
             ORDER BY s.draft_id, s.confirmed_at DESC, s.id DESC""";

    private static final String SOURCE_FILES = """
            SELECT f.draft_id, count(*) AS files
              FROM design.design_source_file f
              JOIN design.design_draft d ON d.id = f.draft_id
             WHERE d.project_id = :project
             GROUP BY f.draft_id""";

    /** A design as stored; {@code countedColours} null until a submission counted them. */
    public record DesignRow(UUID id, String name, String status, UUID templateId, String methodCode, String layout,
                            Integer countedColours, int reviewFlags, List<String> fileRoles) {
    }

    /** What the latest snapshot of a design froze: the method and layout approved, and the confirmed counts. */
    public record SnapshotRow(String methodCode, String layout, int colourCount, int plateCount) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    ProjectPrintSummaryQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The project's designs, archived ones aside, the oldest first. */
    public List<DesignRow> designs(UUID projectId) {
        return jdbc.query(DESIGNS, Map.of("project", projectId), (rs, n) -> new DesignRow(
                rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("status"),
                rs.getObject("template_id", UUID.class), rs.getString("print_method_code"),
                rs.getString("print_layout"),
                rs.getObject("counted_colours", Integer.class), rs.getInt("flags"),
                roles(rs.getArray("roles"))));
    }

    /** The latest snapshot of each design of the project that has one, by design id. */
    public Map<UUID, SnapshotRow> latestSnapshots(UUID projectId) {
        Map<UUID, SnapshotRow> found = new HashMap<>();
        jdbc.query(SNAPSHOTS, Map.of("project", projectId), rs -> {
            found.put(rs.getObject("draft_id", UUID.class),
                    new SnapshotRow(rs.getString("print_method_code"), rs.getString("print_layout"),
                            rs.getInt("colour_count"), rs.getInt("plate_count")));
        });
        return found;
    }

    /** How many source files each design of the project has, by design id; none, absent. */
    public Map<UUID, Integer> sourceFileCounts(UUID projectId) {
        Map<UUID, Integer> found = new HashMap<>();
        jdbc.query(SOURCE_FILES, Map.of("project", projectId),
                rs -> {
                    found.put(rs.getObject("draft_id", UUID.class), rs.getInt("files"));
                });
        return found;
    }

    private static List<String> roles(Array array) throws SQLException {
        return array == null ? List.of() : Arrays.stream((Object[]) array.getArray()).map(String::valueOf).toList();
    }
}
