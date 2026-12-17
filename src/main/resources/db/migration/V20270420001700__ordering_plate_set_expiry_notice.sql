-- =============================================================================
-- The storage periods of plate sets already announced as ending (quote rework 2026-12-15; LUONG-NGHIEP-VU 4.4;
-- KE-HOACH 3.11; THIET-KE j PlateSetExpiring; B3.4). Module: order.
--
-- PlateSetExpiryNoticeJob tells the Production Coordinator and the customer's Sales, plate_setting.expiry_notice_days
-- before it, that a kept set's storage period ends (event PlateSetExpiring), so Sales can ask the customer to reorder
-- before the plates must be paid for again. A storage period is named by its last day: keep_until, worked out by
-- PlateSet.keepUntil from the last production (or the making) plus the method's idle months, or the day the
-- coordinator extended it to. A new production, or "Vẫn dùng được", moves that day and so starts a new period, which is
-- announced in its turn.
--
-- One row per set and period, written in the transaction that publishes the event: the primary key is what makes the
-- next tick of the job, or a second instance after ShedLock let go, publish nothing for a period already announced (it
-- inserts ON CONFLICT DO NOTHING and publishes only what it inserted). The notification side dedupes by the same pair.
--
-- Only a kept set in use is announced (never one made for every run, one not made yet, or one retired), and only on or
-- before its last day: stated again by tg_plate_set_expiry_notice and ck_plate_set_expiry_notice_before_end.
-- Append-only: what was told is not rewritten; the rows leave only with their set.
-- =============================================================================

CREATE TABLE ordering.plate_set_expiry_notice (
    plate_set_id UUID        NOT NULL,
    keep_until   DATE        NOT NULL,
    noticed_on   DATE        NOT NULL,
    noticed_at   TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_plate_set_expiry_notice PRIMARY KEY (plate_set_id, keep_until),
    CONSTRAINT fk_plate_set_expiry_notice_set FOREIGN KEY (plate_set_id) REFERENCES ordering.plate_set (id)
        ON DELETE CASCADE,
    CONSTRAINT ck_plate_set_expiry_notice_day CHECK (noticed_on = (noticed_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date),
    CONSTRAINT ck_plate_set_expiry_notice_before_end CHECK (keep_until >= noticed_on)
);

CREATE FUNCTION ordering.check_plate_set_expiry_notice() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ordering.plate_set s
                    WHERE s.id = NEW.plate_set_id AND s.plate_reuse = 'REUSABLE' AND s.status = 'IN_USE') THEN
        RAISE EXCEPTION 'plate set %: only a kept set in use has a storage period to announce', NEW.plate_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_expiry_notice';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_expiry_notice BEFORE INSERT ON ordering.plate_set_expiry_notice
    FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_expiry_notice();
CREATE TRIGGER tg_plate_set_expiry_notice_append_only BEFORE DELETE OR UPDATE ON ordering.plate_set_expiry_notice
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.plate_set', 'plate_set_id');

COMMENT ON TABLE ordering.plate_set_expiry_notice IS 'B3.4 (LUONG-NGHIEP-VU 4.4): one row per kept plate set and storage period (its keep_until) announced as ending, written with the PlateSetExpiring event. The key makes a period announced once. Append-only.';
COMMENT ON COLUMN ordering.plate_set_expiry_notice.keep_until IS 'The last day of the storage period announced (PlateSet.keepUntil when told); an extension or a new production gives a new day, a new period.';
COMMENT ON COLUMN ordering.plate_set_expiry_notice.noticed_on IS 'The Vietnam day of noticed_at: the day it was told, on or before keep_until.';
