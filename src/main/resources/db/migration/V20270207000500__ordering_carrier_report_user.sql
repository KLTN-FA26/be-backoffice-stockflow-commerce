-- WF-05 redelivery (team decision 2026-12-02): a failed delivery holds the order at once, and the system lifts that
-- hold when the failure is undone before any case waits for Sales - most often by the carrier's own later "delivered"
-- report, which comes from a webhook and names no user. ck_order_hold_resolution wants a resolver, so the resolution
-- names this system user, as the bank feed's receipts name theirs (V20270103000100). A fixed id, read by
-- CarrierReportUser; DISABLED and without a password or a role, so it signs in nowhere.
INSERT INTO identity.app_user (id, username, email, password_hash, full_name, status, version, created_at, created_by)
VALUES ('0193c000-0000-7000-8000-00000000ca01', 'system.carrier-report', 'carrier-report@system.stockflow.invalid',
        NULL, 'Carrier report (system)', 'DISABLED', 0, NOW(), 'flyway')
ON CONFLICT (id) DO NOTHING;
