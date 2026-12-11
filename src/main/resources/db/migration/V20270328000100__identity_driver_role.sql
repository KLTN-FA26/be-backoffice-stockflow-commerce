-- =============================================================================
-- The system role DRIVER (kltn-docs 09 §2 actor "Tài xế", BR-48; owner decisions 11/12/2026 on the board,
-- impl-giao-p1-q3/q4). Module: identity.
--
-- A company driver is a staff account like any other: the System Admin creates it on the users screen (username, a
-- required e-mail, a password) with the role DRIVER and assigns it to warehouses; the driver signs in with username
-- and password. The warehouse manager then keeps the driver's profile of their warehouse (fulfillment.driver_profile,
-- V20270328000200). The role is warehouse-bound (data_scope WAREHOUSE) and holds no permission yet: the driver's own
-- screens come with the delivery rounds, which grant what they need (and advance this role's version, ADR-0008).
-- =============================================================================

INSERT INTO identity.app_role (id, code, name, description, version, created_at, created_by, is_system, data_scope)
VALUES ('a0000001-0000-4000-8000-00000000000e', 'DRIVER', 'Driver',
        'Company driver: drives the company''s vehicles of the assigned warehouses', 0, NOW(), 'flyway', TRUE,
        'WAREHOUSE')
ON CONFLICT (code) DO NOTHING;
