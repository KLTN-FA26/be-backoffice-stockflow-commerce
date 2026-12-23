package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * What the plate price list says, read by a test on its own rather than from the plate set it checks: the demo seed
 * gives every print method a general price ({@code V20270422000560}), and a set born in a test costs that times its
 * plates.
 */
public final class PlatePriceRows {

    private PlatePriceRows() {
    }

    /** The general price of one plate of {@code methodCode}, as it stands. */
    public static BigDecimal general(JdbcTemplate jdbc, String methodCode) {
        return jdbc.queryForObject("SELECT unit_price FROM ordering.plate_price WHERE method_code = ? "
                + "AND print_product_type_id IS NULL", BigDecimal.class, methodCode);
    }

    /** What the plates of set {@code setId} cost by the general price of its method; not read from its own cost. */
    public static BigDecimal listedCostOf(JdbcTemplate jdbc, UUID setId) {
        return jdbc.queryForObject("""
                SELECT p.unit_price * s.plate_count FROM ordering.plate_set s
                  JOIN ordering.plate_price p ON p.method_code = s.method_code AND p.print_product_type_id IS NULL
                 WHERE s.id = ?""", BigDecimal.class, setId);
    }
}
