-- P7b (kltn-docs 16, 17 §4.16): the "Giao thiếu N thùng" card goes into the customer's conversation, kind
-- DELIVERY_SHORTFALL - the customer's view of the card, never LPNs, incidents, internal notes or staff names.
ALTER TABLE chat.message DROP CONSTRAINT ck_message_card_kind;
ALTER TABLE chat.message ADD CONSTRAINT ck_message_card_kind CHECK (card_kind IS NULL OR card_kind IN ('QUOTE_REQUEST',
    'QUOTE', 'CONTRACT', 'PAYMENT_INFO', 'PAYMENT_REMINDER', 'SAMPLE_APPROVAL', 'INVOICE', 'ORDER_STATUS',
    'PRODUCTION_PROGRESS', 'CSAT_SURVEY', 'CANCELLATION_REQUEST', 'RETURN_REQUEST', 'DELIVERY_FAILURE',
    'DELIVERY_SHORTFALL'));
