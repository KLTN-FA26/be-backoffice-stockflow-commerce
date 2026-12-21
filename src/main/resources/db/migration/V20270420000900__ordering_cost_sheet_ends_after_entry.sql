-- =============================================================================
-- ADR-0021, SOAT-CODE-1 F2: a cost sheet ends on or after the Vietnam day it is entered (CostSheet.enter, refusal
-- COST_SHEET_VALIDITY_INVALID on validUntil).
--
-- A sheet saved for a SKU supersedes the one in force at once. One whose last day had already passed (a backdated
-- start with the default length, a mistyped year) would replace a valid sheet with an expired one: the SKU would read
-- COST_EXPIRED and every quote line of it would lose its band until someone noticed.
--
-- V20270420000600 bounded only the first day, and its header said a copy of an expired parent's sheet (T2) is saved
-- expired. That case does not exist: tg_sku_cost_sheet_origin takes a COPIED_FROM_PARENT row only from a parent sheet
-- in force at the copy, with the same last day, so the copy ends on or after the day it is made. An extension (T1b)
-- runs from the day it is made. The rule therefore holds for every origin, and is stated for all of them.
--
-- It reads entered_at, which never changes (tg_sku_cost_sheet_immutable), not now(): a sheet that expires later stays
-- valid against it. Every existing row satisfies it (the demo sheets run 2026-11-01..2027-12-31, entered 2026-11-01).
-- =============================================================================

ALTER TABLE ordering.sku_cost_sheet
    DROP CONSTRAINT ck_sku_cost_sheet_window,
    ADD CONSTRAINT ck_sku_cost_sheet_window
        CHECK (valid_from <= (entered_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
           AND valid_until >= (entered_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date);
