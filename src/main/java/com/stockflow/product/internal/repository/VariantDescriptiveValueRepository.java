package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.domain.DescriptiveValue;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Each variant's values of its product's descriptive attributes ({@code product.variant_descriptive_values}, kltn-docs
 * 13 chốt lại 2026-12-04). The rules are {@code ProductAttributeSet.variantValues}'s and the trigger's; this only
 * reads and writes rows.
 *
 * <p>A variant's set is written whole: its rows are deleted, then the set inserted, in that order, so a single value
 * that changes never meets its old row at the trigger or {@code uk_variant_descriptive_values_scalar}. Callers hold the
 * product's row lock, so two writers of one variant wait for each other.</p>
 */
@Repository
public class VariantDescriptiveValueRepository {

    private final JdbcTemplate jdbc;

    public VariantDescriptiveValueRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether {@code variantId} is a variant of {@code productId}. */
    public boolean belongs(UUID productId, UUID variantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from product.variants where id = ? and product_id = ?)", Boolean.class,
                variantId, productId));
    }

    /** The product's variants that are not OBSOLETE: what "every variant" means when values are applied to all. */
    public List<UUID> liveVariants(UUID productId) {
        return jdbc.queryForList("select id from product.variants where product_id = ? and status <> 'OBSOLETE'"
                + " order by position, id", UUID.class, productId);
    }

    /** The values of {@code variantIds} in one statement: variant id → attribute id → values. */
    public Map<UUID, Map<UUID, List<DescriptiveValue>>> load(Collection<UUID> variantIds) {
        if (variantIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(variantIds.size(), "?"));
        Map<UUID, Map<UUID, List<DescriptiveValue>>> result = new HashMap<>();
        jdbc.query("""
                select d.variant_id, pa.attribute_id, d.id, d.attribute_value_id, d.value_text, d.value_number,
                       d.value_boolean
                from product.variant_descriptive_values d
                join product.product_attributes pa on pa.id = d.product_attribute_id
                where d.variant_id in (%s) order by d.id
                """.formatted(placeholders), rs -> {
            result.computeIfAbsent(rs.getObject(1, UUID.class), k -> new HashMap<>())
                    .computeIfAbsent(rs.getObject(2, UUID.class), k -> new ArrayList<>())
                    .add(new DescriptiveValue(rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                            rs.getString(5), rs.getBigDecimal(6), (Boolean) rs.getObject(7)));
        }, variantIds.toArray());
        return result;
    }

    /**
     * Makes a variant's values exactly {@code values}.
     *
     * @param values product attribute row id → values
     */
    public void replace(UUID variantId, Map<UUID, List<DescriptiveValue>> values, String by) {
        jdbc.update("delete from product.variant_descriptive_values where variant_id = ?", variantId);
        List<Object[]> rows = new ArrayList<>();
        values.forEach((productAttributeId, list) -> list.forEach(v -> rows.add(new Object[] {
                v.id(), variantId, productAttributeId, v.valueId(), v.text(), v.number(), v.bool(), by})));
        if (rows.isEmpty()) return;
        jdbc.batchUpdate("""
                insert into product.variant_descriptive_values (id, variant_id, product_attribute_id,
                    attribute_value_id, value_text, value_number, value_boolean, created_by)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
    }
}
