-- =============================================================================
-- design: a customer withdraws a design that still waits for Sales (owner item 5, 2026-12-14). Module: design.
--
-- The design becomes a draft again and its row of the open review round closes with outcome WITHDRAWN: the customer
-- took it back before anyone decided it, so no Sales outcome is written (sales_outcome stays NULL) and nobody returned
-- it. A round whose every row has an outcome closes as it does today (DesignReviewRounds), withdrawn rows included.
-- The decision history records it as WITHDRAWN, by the customer.
--
-- What each change states (also stated in DesignReviewRoundDesignJpaEntity.withdraw and DesignDraftJpaEntity):
--   ck_design_review_round_design_outcome   APPROVED, RETURNED or WITHDRAWN;
--   ck_design_review_round_design_order     the coordinator's outcome needs a Sales outcome - except a withdrawal,
--                                           which comes before Sales decided;
--   ck_design_review_round_design_withdrawn a withdrawn row has no Sales outcome: once Sales forwarded or returned the
--                                           design it is no longer the customer's to take back;
--   ck_design_decision_type                 the history's list grows by WITHDRAWN.
-- No row holds WITHDRAWN yet: nothing to backfill.
-- =============================================================================

ALTER TABLE design.design_review_round_design
    DROP CONSTRAINT ck_design_review_round_design_outcome,
    ADD CONSTRAINT ck_design_review_round_design_outcome
        CHECK (outcome IS NULL OR outcome IN ('APPROVED', 'RETURNED', 'WITHDRAWN')),
    DROP CONSTRAINT ck_design_review_round_design_order,
    ADD CONSTRAINT ck_design_review_round_design_order
        CHECK (outcome IS NULL OR sales_outcome IS NOT NULL OR outcome = 'WITHDRAWN'),
    ADD CONSTRAINT ck_design_review_round_design_withdrawn
        CHECK (outcome IS DISTINCT FROM 'WITHDRAWN' OR sales_outcome IS NULL);

COMMENT ON COLUMN design.design_review_round_design.outcome IS 'APPROVED or RETURNED (by the coordinator, or by Sales with sales_outcome RETURNED), or WITHDRAWN by the customer while the design waited for Sales; NULL while it waits.';

ALTER TABLE design.design_decision DROP CONSTRAINT ck_design_decision_type;
ALTER TABLE design.design_decision ADD CONSTRAINT ck_design_decision_type CHECK (decision IN (
    'CREATED', 'DERIVED_FROM_SNAPSHOT', 'PREFLIGHT_FAILED', 'SUBMITTED_FOR_REVIEW', 'RETURNED', 'APPROVED',
    'ARCHIVED', 'QUOTE_REQUESTED', 'ADDED_TO_PROJECT', 'REMOVED_FROM_PROJECT', 'SALES_FORWARDED', 'SALES_RETURNED',
    'WITHDRAWN'));
