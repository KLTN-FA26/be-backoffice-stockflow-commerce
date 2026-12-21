-- =============================================================================
-- Quote rework 2026-12-18 (THIET-KE-BE L4, HOP-DONG-API §10): how many deliveries the customer would like, asked
-- beside their delivery dates. Optional; 1 to 20, the most batches a pricing request takes (DeliveryBatchSplit). With
-- two or more desired dates it is their count - the server fills it - so the two never disagree
-- (ck_design_project_quote_request_batches). Sales' prefill of a pricing request starts from it.
-- Requests asked before with several dates are given their count here.
-- =============================================================================

ALTER TABLE design.design_project_quote_request
    ADD COLUMN desired_batch_count SMALLINT,
    ADD CONSTRAINT ck_design_project_quote_request_batch_count
        CHECK (desired_batch_count IS NULL OR desired_batch_count BETWEEN 1 AND 20);

UPDATE design.design_project_quote_request
   SET desired_batch_count = cardinality(desired_delivery_dates)
 WHERE cardinality(desired_delivery_dates) >= 2;

ALTER TABLE design.design_project_quote_request
    ADD CONSTRAINT ck_design_project_quote_request_batches
        CHECK (desired_batch_count IS NULL OR cardinality(desired_delivery_dates) < 2
               OR desired_batch_count = cardinality(desired_delivery_dates));
