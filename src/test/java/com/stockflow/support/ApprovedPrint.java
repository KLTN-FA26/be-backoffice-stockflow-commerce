package com.stockflow.support;

import java.util.UUID;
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
        if (move.contains("'PENDING_REVIEW'")) {
            forwarded(jdbc, draftId);
        } else if (move.contains("'SALES_REVIEW'")) {
            waitingForSales(jdbc, draftId);
        }
        jdbc.update("UPDATE design.design_document d SET document = s.doc, "
                + "checksum = encode(sha256(convert_to(s.doc, 'UTF8')), 'hex') "
                + "FROM (SELECT draft_id, jsonb_set(document::jsonb, '{print}', "
                + "'{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\",\"inks\":[]}'::jsonb)::text AS doc "
                + "FROM design.design_document WHERE draft_id = ?::uuid) s WHERE d.draft_id = s.draft_id",
                draftId.toString());
        jdbc.update("UPDATE design.design_draft SET " + move + ", print_method_code = 'SCREEN', "
                + "print_layout = 'ONE_SIDE', counted_colours = 0, review_flags = '[]'::jsonb WHERE id = ?::uuid", draftId.toString());
    }

    /**
     * The review round a submission opens, for a design a test then moves to {@code PENDING_REVIEW} by hand, as Sales
     * left it once they forwarded it (design-3d-print plan §11): an open round of the design's project - one made for
     * its customer when it is in none - with the customer's commitment to the image rights, and the design's row
     * forwarded by the demo seed's Sales Manager ({@code tg_design_draft_review_step} asks for it). Run before the move:
     * the check reads the row when the design's status changes.
     */
    public static UUID forwarded(JdbcTemplate jdbc, Object draftId) {
        return round(jdbc, draftId, true);
    }

    /** As {@link #forwarded}, the row not handled by Sales yet: for a design moved to {@code SALES_REVIEW} by hand. */
    public static UUID waitingForSales(JdbcTemplate jdbc, Object draftId) {
        return round(jdbc, draftId, false);
    }

    private static UUID round(JdbcTemplate jdbc, Object draftId, boolean forwarded) {
        UUID round = UUID.randomUUID();
        jdbc.update("INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, "
                + "created_at) SELECT gen_random_uuid(), d.customer_id, d.owner_user_id, 'Round of a test', 'ACTIVE', 0, "
                + "NOW() FROM design.design_draft d WHERE d.id = ?::uuid AND d.project_id IS NULL "
                + "AND NOT EXISTS (SELECT 1 FROM design.design_project p WHERE p.customer_id = d.customer_id)",
                draftId.toString());
        jdbc.update("INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, version, "
                + "created_at, image_rights_terms) SELECT ?::uuid, COALESCE(d.project_id, (SELECT p.id FROM "
                + "design.design_project p WHERE p.customer_id = d.customer_id ORDER BY p.id LIMIT 1)), "
                + "d.owner_user_id, NOW(), 0, NOW(), 'IMAGE-RIGHTS/1' FROM design.design_draft d WHERE d.id = ?::uuid",
                round.toString(), draftId.toString());
        jdbc.update("INSERT INTO design.design_review_round_design (round_id, draft_id, sales_outcome, "
                + "sales_decided_at, sales_decided_by) SELECT ?::uuid, ?::uuid, "
                + (forwarded ? "'FORWARDED', NOW(), " + SALES_MANAGER : "NULL, NULL, NULL"),
                round.toString(), draftId.toString());
        return round;
    }

    /** The demo seed's first active Sales Manager, who forwards what a test moves by hand. */
    public static final String SALES_MANAGER = "(SELECT u.id FROM identity.app_user u "
            + "JOIN identity.user_role ur ON ur.user_id = u.id JOIN identity.app_role ar ON ar.id = ur.role_id "
            + "WHERE ar.code = 'SALES_MANAGER' AND u.status = 'ACTIVE' ORDER BY u.username LIMIT 1)";
}
