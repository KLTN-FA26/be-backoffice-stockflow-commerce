-- =============================================================================
-- One code per trip, made when the load plan is confirmed (kltn-docs 09 §4.1, §4.4, BR-24; XR-2, 10/12/2026).
--
-- A trip (dispatch_load) made from now on is coded in the layout the waybill number had:
--
--     <company>-<warehouse prefix>-<YYMMDD>-<3-digit sequence of that warehouse on that day>-<Luhn check digit>
--     e.g. SFC-HAN-261211-001-4 (the check digit is the Luhn digit of the date and the sequence)
--
-- There is no waybill number any more: the trip code is the one code, printed as the barcode of the handover record.
-- Trips of before keep their LD-yyyyMMdd-nnnn code and their waybill number, read-only.
--
--   * The counter the waybill numbers were drawn from is the trip codes' counter: one row per (warehouse, Vietnam day),
--     upserted by the plan's confirmation and locked until it ends. Sharing it means a trip code never equals a waybill
--     number given out the same day, so a code typed in the search or "Thử quét" names one trip. Renamed to say so.
--   * dispatch_load.code is widened to 64: a company code and a warehouse prefix of 10 characters each, and a sequence
--     past 999, do not fit in 30.
-- =============================================================================

ALTER TABLE fulfillment.waybill_counter RENAME TO trip_code_counter;
ALTER TABLE fulfillment.trip_code_counter RENAME CONSTRAINT pk_waybill_counter TO pk_trip_code_counter;
ALTER TABLE fulfillment.trip_code_counter RENAME CONSTRAINT fk_waybill_counter_warehouse TO fk_trip_code_counter_warehouse;
ALTER TABLE fulfillment.trip_code_counter RENAME CONSTRAINT ck_waybill_counter_seq TO ck_trip_code_counter_seq;
COMMENT ON TABLE fulfillment.trip_code_counter IS 'BR-24: the last sequence of trip codes (and, before XR-2, waybill numbers) given out per warehouse and Vietnam day; upserted under the plan confirmation''s lock, never max() + 1, never going back.';

ALTER TABLE fulfillment.dispatch_load ALTER COLUMN code TYPE character varying(64);
COMMENT ON COLUMN fulfillment.dispatch_load.code IS 'BR-24: the trip code, the trip''s one code - <company>-<warehouse prefix>-<YYMMDD>-<sequence>-<Luhn digit>, made at the plan''s confirmation; LD-yyyyMMdd-nnnn on trips of before. Never typed, never changed.';
