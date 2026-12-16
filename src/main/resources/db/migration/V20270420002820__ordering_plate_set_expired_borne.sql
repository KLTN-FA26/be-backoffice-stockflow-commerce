-- =============================================================================
-- ordering: the company bears the remake of expired plates only when a quote was agreed before they expired
-- (SOAT-LUONG-A A2; LUONG-NGHIEP-VU 4.3, line 289). Module: order. Java says it first (PlateSet.requireExpiryBorne,
-- PlateSetService.remake, PlateUsageQuery.quoteAgreedBy).
--
-- Plates made again because they wore out or passed their storage day are the customer's: the quote carries a plate
-- fee line, and only Sales waive it - a fee below the plates' cost the Sales Manager approves. The coordinator's
-- "company bears it" on REMAKE_EXPIRED was a flag with no condition: the fee rule then refused the fee line
-- (COMPANY_BORNE) and no manager ever saw the waiver.
--
--   ck_plate_set_expired_borne   a company-borne REMAKE_EXPIRED says why (note).
--   tg_plate_set_expired_borne   at birth, a company-borne REMAKE_EXPIRED needs a standing quote (SENT, ACCEPTED or
--                                CONVERTED) of a SKU of the set it replaces, sent by now. The storage day itself is
--                                worked out in Java (PlateSet.keepUntil: method limits, uses, extensions), which
--                                checks "sent by the storage day"; the database checks what it can see.
-- Existing rows: a company-borne REMAKE_EXPIRED with no note gets one saying the reason was not recorded.
-- =============================================================================

ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
UPDATE ordering.plate_set SET note = 'Company-borne before SOAT-LUONG-A A2: no reason recorded', last_modified_by = 'flyway'
 WHERE company_borne AND cause = 'REMAKE_EXPIRED' AND note IS NULL;
ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;

ALTER TABLE ordering.plate_set ADD CONSTRAINT ck_plate_set_expired_borne
    CHECK (NOT (company_borne AND cause = 'REMAKE_EXPIRED') OR note IS NOT NULL);

CREATE FUNCTION ordering.check_plate_set_expired_borne() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ordering.quote q
                     JOIN ordering.quote_line l ON l.quote_id = q.id
                     JOIN ordering.plate_set_sku p ON p.sku = l.sku AND p.plate_set_id = NEW.based_on_set_id
                    WHERE q.status IN ('SENT', 'ACCEPTED', 'CONVERTED') AND q.sent_at IS NOT NULL
                      AND q.sent_at <= now()) THEN
        RAISE EXCEPTION 'plate set %: the company bears a remake of expired plates only for a quote agreed before they expired (the customer pays; a waiver is the Sales Manager''s)',
            NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_expired_borne';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_expired_borne BEFORE INSERT ON ordering.plate_set
    FOR EACH ROW WHEN (NEW.company_borne AND NEW.cause = 'REMAKE_EXPIRED')
    EXECUTE FUNCTION ordering.check_plate_set_expired_borne();

COMMENT ON CONSTRAINT ck_plate_set_expired_borne ON ordering.plate_set IS 'SOAT-LUONG-A A2: the company bears expired plates made again only with a reason recorded (and a quote agreed before they expired: tg_plate_set_expired_borne).';
