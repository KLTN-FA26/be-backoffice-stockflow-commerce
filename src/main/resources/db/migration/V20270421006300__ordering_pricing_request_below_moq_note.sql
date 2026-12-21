-- Owner decision 18/12/2026 (QUYET-DINH, MOQ): a request below a SKU's minimum order quantity is not refused - Sales may
-- have agreed a price for that order - but Sales must say why. The note is written with the request (or the revision)
-- and never changed. Whether a line is below its SKU's MOQ is the catalogue's fact at confirmation, so the service
-- requires the note (PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED); the table states what it can: never blank, never changed.

ALTER TABLE ordering.pricing_request
    ADD COLUMN below_moq_note VARCHAR(500),
    ADD CONSTRAINT ck_pricing_request_below_moq_note CHECK (below_moq_note IS NULL OR btrim(below_moq_note) <> '');

COMMENT ON COLUMN ordering.pricing_request.below_moq_note IS 'Owner decision 18/12/2026: why Sales send a request with a line below its SKU''s MOQ (required then, by the service); NULL otherwise. Never changes.';

CREATE TRIGGER tg_pricing_request_below_moq_note_frozen BEFORE UPDATE ON ordering.pricing_request
    FOR EACH ROW EXECUTE FUNCTION ordering.forbid_any_update_of('below_moq_note');
