package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Copies of one row of the demo seed, for a test that needs five rows of a list and cares only about the order the list
 * puts them in ({@link UpdatedOrderProbe}): the list's own fixture - a delivered shipment, a posted count, a design in
 * review - is the demo's, and what is being tested is the sort.
 *
 * <p>A copy has a new id and, in every text column a unique index covers on its own, a value no other row has; it lies in
 * the same warehouse, customer and status as the row it came from, so the list's scope and filters see it as they see
 * that row. A table with another kind of unique column fails the insert and the assertion names it - use that table's own
 * fixture instead. Rows the copy points to are shared; {@link #delete} removes the copies, which nothing points to.</p>
 */
public final class RowClones {

    private RowClones() {
    }

    /**
     * Five copies of {@code templateId}, which must be a row of {@code table} (schema-qualified); {@code nullColumns} are
     * left empty in them (a reference that is a key of the row it points to, and cannot be shared).
     */
    public static List<UUID> five(JdbcTemplate jdbc, TransactionTemplate tx, String table, UUID templateId,
                                  String... nullColumns) {
        String[] name = table.split("\\.");
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                 WHERE table_schema = ? AND table_name = ? AND is_generated = 'NEVER' AND identity_generation IS NULL
                 ORDER BY ordinal_position""", String.class, name[0], name[1]);
        assertThat(columns).as("columns of %s", table).contains("id");
        List<String> foreignKeys = jdbc.queryForList("""
                SELECT a.attname FROM pg_constraint c JOIN pg_attribute a ON a.attrelid = c.conrelid
                  AND a.attnum = ANY (c.conkey) WHERE c.contype = 'f' AND c.conrelid = ?::regclass""", String.class,
                table);
        List<String> uniqueText = new ArrayList<>();
        List<String> uniqueUuid = new ArrayList<>();
        jdbc.query("""
                SELECT a.attname AS name, format_type(a.atttypid, a.atttypmod) AS type
                  FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                 WHERE i.indrelid = ?::regclass AND i.indisunique AND NOT i.indisprimary AND i.indnatts = 1""",
                rs -> {
                    String column = rs.getString("name");
                    String type = rs.getString("type");
                    if (type.startsWith("character")) {
                        uniqueText.add(column);
                    } else {
                        assertThat(type).as("%s.%s is unique on its own and neither text nor a plain uuid", table, column)
                                .isEqualTo("uuid");
                        assertThat(foreignKeys).as("%s.%s is a unique reference to another row: name a fixture of its "
                                + "own", table, column).doesNotContain(column);
                        uniqueUuid.add(column);
                    }
                }, table);
        List<String> emptied = List.of(nullColumns);
        List<UUID> ids = new ArrayList<>();
        tx.executeWithoutResult(s -> {
            for (int n = 0; n < 5; n++) {
                UUID id = UUID.randomUUID();
                List<Object> args = new ArrayList<>();
                List<String> select = new ArrayList<>();
                for (String column : columns) {
                    if (column.equals("id")) {
                        select.add("?");
                        args.add(id);
                    } else if (emptied.contains(column)) {
                        select.add("NULL");
                    } else if (uniqueUuid.contains(column)) {
                        select.add("gen_random_uuid()");
                    } else if (uniqueText.contains(column)) {
                        select.add("left(" + column + ", 20) || '-' || ?");
                        args.add(UUID.randomUUID().toString().replace("-", "").substring(0, 8));
                    } else {
                        select.add(column);
                    }
                }
                args.add(templateId);
                jdbc.update("INSERT INTO " + table + " (" + String.join(", ", columns) + ") SELECT "
                        + String.join(", ", select) + " FROM " + table + " WHERE id = ?", args.toArray());
                ids.add(id);
            }
        });
        return ids;
    }

    /** Removes the copies. */
    public static void delete(JdbcTemplate jdbc, TransactionTemplate tx, String table, List<UUID> ids) {
        tx.executeWithoutResult(s -> ids.forEach(id -> jdbc.update("DELETE FROM " + table + " WHERE id = ?", id)));
    }
}
