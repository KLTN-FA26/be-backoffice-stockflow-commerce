-- Goong's address suggestions are gone (owner decision 2026-12-02, Q12; kltn-docs 18 BR-13): an address is the text
-- the user typed. The point a picked suggestion kept (V20270201000100) was only ever sent to the carrier's API, which
-- the system no longer calls (V20270206000100).
ALTER TABLE customer.address
    DROP CONSTRAINT IF EXISTS ck_address_geo,
    DROP COLUMN latitude,
    DROP COLUMN longitude,
    DROP COLUMN geo_source;
