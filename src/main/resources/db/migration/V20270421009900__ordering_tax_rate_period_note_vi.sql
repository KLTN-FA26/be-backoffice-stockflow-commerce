-- The note of the VAT reduction seeded by V20261201000200 is read by the back office (the tax rate periods screen) and
-- was written in English. Notes are business text, so it is rewritten in Vietnamese, saying the same thing: the decree,
-- the rate it brings STANDARD down from and to, and the days of the row.
--
-- Data only, no constraint changes. Only the seeded row with the note it was given is touched: a period somebody
-- entered or edited by hand keeps its own note.

UPDATE ordering.tax_rate_period
   SET note = 'Nghị định 174/2025/NĐ-CP: giảm thuế GTGT từ 10% xuống 8%, từ 01/07/2025 đến hết 31/12/2026'
 WHERE tax_class = 'STANDARD'
   AND valid_from = DATE '2025-07-01'
   AND valid_to = DATE '2026-12-31'
   AND note = 'Nghị định 174/2025/NĐ-CP: VAT reduced from 10% to 8%, 01/07/2025 - 31/12/2026';
