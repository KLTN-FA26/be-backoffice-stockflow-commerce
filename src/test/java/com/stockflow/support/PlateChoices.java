package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * The plate choice the Production Coordinator sends with an approval over HTTP (KE-HOACH 3.11.4; B2.0): every approval
 * names one, or it is refused with {@code PLATE_CHOICE_REQUIRED}. A test that only needs the design approved sends the
 * choice its print method always allows: {@code PER_RUN} for a method whose plates are made for every run, {@code NEW}
 * otherwise, at a plausible cost.
 */
public final class PlateChoices {

    private PlateChoices() {
    }

    /** The {@code "plateChoice"} member, with its leading comma, for design {@code designId} as its draft stands. */
    public static String member(JdbcTemplate jdbc, String designId) {
        String reuse = jdbc.queryForObject("""
                SELECT m.plate_reuse FROM design.design_draft d
                  JOIN product.print_methods m ON m.code = d.print_method_code
                 WHERE d.id = ?::uuid""", String.class, designId);
        return "PER_RUN".equals(reuse) ? ",\"plateChoice\":{\"kind\":\"PER_RUN\",\"cost\":400000}"
                : ",\"plateChoice\":{\"kind\":\"NEW\",\"cost\":1200000}";
    }

    public static String member(JdbcTemplate jdbc, UUID designId) {
        return member(jdbc, designId.toString());
    }
}
