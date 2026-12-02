-- The in-app messages of the removed features (owner decision 2026-12-02): a carrier cancelling an Ahamove order
-- (CARRIER_BOOKING) and the freight overrun requests and decisions (FREIGHT_OVERRUN). Their links lead to screens that
-- are gone and nothing will ever close them, so they go rather than wait in the inbox.
DELETE FROM notification.user_notification WHERE category IN ('CARRIER_BOOKING', 'FREIGHT_OVERRUN');
