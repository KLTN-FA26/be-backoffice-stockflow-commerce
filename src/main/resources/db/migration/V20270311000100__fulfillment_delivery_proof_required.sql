-- =============================================================================
-- Proof of every delivery outcome a person sets (owner decision 04/12/2026, closes kltn-docs open question E16;
-- 09 §4.3 steps 2 and 5, BR-28): "thẻ xác nhận giao thành công phải yêu cầu tải hình làm bằng chứng".
--
--   * Recording a shipment DELIVERED takes 1-5 files (PDF or image), kept as its proofs of delivery
--     (shipment_pod_file) in the same transaction as the outcome.
--   * Every correction of an outcome (DELIVERED <-> DELIVERY_FAILED) takes 1-5 files too, even when the shipment already
--     has a proof of delivery. Corrected to DELIVERED they are proofs of delivery naming the correction
--     (shipment_pod_file.correction_id); corrected to DELIVERY_FAILED they are kept with the correction
--     (delivery_outcome_correction_file).
--   * A failed delivery recorded the first time, a return to the warehouse and the waybill files stay without files.
--
-- The aggregate's rule stated again in the database, for what is written from now on only:
--   tg_shipment_delivered_proof           a shipment moved to DELIVERED by an UPDATE has a proof of delivery at commit;
--   tg_delivery_outcome_correction_proof  a correction inserted has its files at commit (either table).
-- Shipments delivered before this migration without a proof of delivery stay as they are (owner decision: no backfill):
-- nothing here reads them, and an INSERT of a shipment is not a transition.
-- =============================================================================

ALTER TABLE fulfillment.shipment_pod_file ADD COLUMN correction_id UUID;
ALTER TABLE fulfillment.shipment_pod_file
    ADD CONSTRAINT fk_shipment_pod_file_correction FOREIGN KEY (correction_id)
        REFERENCES fulfillment.delivery_outcome_correction (id);
CREATE INDEX ix_shipment_pod_file_correction ON fulfillment.shipment_pod_file (correction_id)
    WHERE correction_id IS NOT NULL;
-- New proofs of delivery are PDFs or images (ShipmentPodFiles.requireProofType); rows from before were checked by the
-- application the same way, but are not re-read here.
ALTER TABLE fulfillment.shipment_pod_file
    ADD CONSTRAINT ck_shipment_pod_file_type CHECK (
        content_type = 'application/pdf' OR content_type LIKE 'image/%') NOT VALID;

COMMENT ON COLUMN fulfillment.shipment_pod_file.correction_id IS
    'Set when the file is the evidence of a correction to DELIVERED (09 §4.3 step 5, decision 04/12/2026); NULL for a proof kept when the delivery was recorded or added afterwards.';

CREATE TABLE fulfillment.delivery_outcome_correction_file (
    id               UUID          NOT NULL,
    correction_id    UUID          NOT NULL,
    storage_key      VARCHAR(512)  NOT NULL,
    file_name        VARCHAR(255)  NOT NULL,
    content_type     VARCHAR(100)  NOT NULL,
    size_bytes       BIGINT        NOT NULL,
    uploaded_by      UUID          NOT NULL,
    uploaded_at      TIMESTAMPTZ   NOT NULL,
    version          BIGINT        NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT pk_delivery_outcome_correction_file PRIMARY KEY (id),
    CONSTRAINT fk_delivery_outcome_correction_file_correction FOREIGN KEY (correction_id)
        REFERENCES fulfillment.delivery_outcome_correction (id),
    CONSTRAINT fk_delivery_outcome_correction_file_uploaded_by FOREIGN KEY (uploaded_by)
        REFERENCES identity.app_user (id),
    CONSTRAINT ck_delivery_outcome_correction_file_key CHECK (storage_key LIKE 'documents/%'),
    CONSTRAINT ck_delivery_outcome_correction_file_type CHECK (
        content_type = 'application/pdf' OR content_type LIKE 'image/%'),
    CONSTRAINT ck_delivery_outcome_correction_file_size CHECK (size_bytes > 0),
    CONSTRAINT uk_delivery_outcome_correction_file_key UNIQUE (correction_id, storage_key)
);
CREATE INDEX ix_delivery_outcome_correction_file_correction
    ON fulfillment.delivery_outcome_correction_file (correction_id);

COMMENT ON TABLE fulfillment.delivery_outcome_correction_file IS
    'Evidence of a correction of a delivery to a failure (09 §4.3 step 5, decision 04/12/2026): 1-5 PDFs or images; staff only. A correction to DELIVERED keeps its files as proofs of delivery instead (shipment_pod_file.correction_id).';

-- A file of a correction is never rewritten: the correction it proves is append-only.
CREATE FUNCTION fulfillment.refuse_delivery_outcome_correction_file_change() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'delivery_outcome_correction_file % is evidence of a correction and is never changed', OLD.id
        USING ERRCODE = '23514';
END $$;

CREATE TRIGGER trg_delivery_outcome_correction_file_append_only
    BEFORE UPDATE OR DELETE ON fulfillment.delivery_outcome_correction_file
    FOR EACH ROW EXECUTE FUNCTION fulfillment.refuse_delivery_outcome_correction_file_change();

-- A shipment that becomes DELIVERED has a proof of delivery when the transaction commits. Read again at commit: a
-- transaction that moved it on (a correction to a failure in the same unit of work) is judged on where it ends.
CREATE FUNCTION fulfillment.check_shipment_delivered_proof() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM fulfillment.shipment s WHERE s.id = NEW.id AND s.status = 'DELIVERED')
       AND NOT EXISTS (SELECT 1 FROM fulfillment.shipment_pod_file f WHERE f.shipment_id = NEW.id) THEN
        RAISE EXCEPTION 'shipment % is DELIVERED without a proof of delivery (09 §4.3 step 2)', NEW.id
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER tg_shipment_delivered_proof
    AFTER UPDATE OF status ON fulfillment.shipment DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.status = 'DELIVERED' AND OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION fulfillment.check_shipment_delivered_proof();

-- Every correction has its evidence when the transaction commits: proofs of delivery naming it (to DELIVERED) or files
-- of its own (to DELIVERY_FAILED).
CREATE FUNCTION fulfillment.check_delivery_outcome_correction_proof() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.to_status = 'DELIVERED' THEN
        IF NOT EXISTS (SELECT 1 FROM fulfillment.shipment_pod_file f
                        WHERE f.correction_id = NEW.id AND f.shipment_id = NEW.shipment_id) THEN
            RAISE EXCEPTION 'correction % to DELIVERED has no proof of delivery (09 §4.3 step 5)', NEW.id
                USING ERRCODE = '23514';
        END IF;
    ELSIF NOT EXISTS (SELECT 1 FROM fulfillment.delivery_outcome_correction_file f WHERE f.correction_id = NEW.id) THEN
        RAISE EXCEPTION 'correction % to % has no evidence (09 §4.3 step 5)', NEW.id, NEW.to_status
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER tg_delivery_outcome_correction_proof
    AFTER INSERT ON fulfillment.delivery_outcome_correction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_delivery_outcome_correction_proof();
