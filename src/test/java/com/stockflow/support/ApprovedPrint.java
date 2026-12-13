package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The print columns a snapshot written by hand needs since V20270411000300 (design-3d-print data design c12): screen
 * on one side, two colours on two screens, and the effective rule of the demo cup's template for it, as an approval
 * would freeze it. Appended to an {@code INSERT INTO design.design_snapshot}: {@link #COLUMNS} after its column list,
 * {@link #VALUES} after its values.
 *
 * <p>The rule is read from the demo seed's template ({@code demo:wf02:template:LY-GIAY-DEMO-12OZ}), whose cell exists
 * in the migrations: a snapshot freezes a rule, it does not name the template it came from.</p>
 */
public final class ApprovedPrint {

    public static final String COLUMNS = ", print_method_code, print_layout, colour_count, plate_count, print_rule";

    public static final String VALUES = ", 'SCREEN', 'ONE_SIDE', 2, 2, product.effective_print_rule('"
            + DemoData.demoId("demo:wf02:template:LY-GIAY-DEMO-12OZ") + "'::uuid, 'SCREEN', 'ONE_SIDE')";

    private ApprovedPrint() {
    }

    /**
     * Gives a design on a template what a submission leaves on it, for a test that moves its status by hand: screen on
     * one side in its layout document (if it has one) and in its columns - {@code tg_design_draft_print_block} keeps the
     * two equal - and the colours counted, with no flags ({@code ck_design_draft_print_submitted}), in the
     * same statement as {@code move}, the SET list that moves the status (the checks read the row as a whole).
     */
    public static void submitted(JdbcTemplate jdbc, Object draftId, String move) {
        jdbc.update("UPDATE design.design_document d SET document = s.doc, "
                + "checksum = encode(sha256(convert_to(s.doc, 'UTF8')), 'hex') "
                + "FROM (SELECT draft_id, jsonb_set(document::jsonb, '{print}', "
                + "'{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\",\"inks\":[]}'::jsonb)::text AS doc "
                + "FROM design.design_document WHERE draft_id = ?::uuid) s WHERE d.draft_id = s.draft_id",
                draftId.toString());
        jdbc.update("UPDATE design.design_draft SET " + move + ", print_method_code = 'SCREEN', "
                + "print_layout = 'ONE_SIDE', counted_colours = 0, review_flags = '[]'::jsonb WHERE id = ?::uuid", draftId.toString());
    }
}
