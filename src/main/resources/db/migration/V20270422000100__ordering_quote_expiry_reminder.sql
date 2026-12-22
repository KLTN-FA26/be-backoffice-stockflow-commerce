-- Quote follow-up (plan ban-hang 2026-12-21, A1): a few days before a sent quote's validity ends the customer is reminded
-- (bell and e-mail) and its salesperson hears of it too. Once per revision sent: every send is a new revision
-- (Quote.send after reopen or withdraw moves it), and a revision is sent once, so (quote, revision) names one sending.
-- The row is written in the same statement that picks the quote and in the same transaction as the event the reminder
-- goes out by (QuoteExpiringSoon, after commit), so a second run, a restart or a second instance after ShedLock let go
-- finds it reminded and sends nothing. The service states when a reminder is due; the table states what it can: once
-- per revision (the key), before the validity ends, never changed.

CREATE TABLE ordering.quote_expiry_reminder (
    quote_id    UUID        NOT NULL REFERENCES ordering.quote (id) ON DELETE CASCADE,
    revision    INTEGER     NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL,
    reminded_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_quote_expiry_reminder PRIMARY KEY (quote_id, revision),
    CONSTRAINT ck_quote_expiry_reminder_revision CHECK (revision >= 1),
    CONSTRAINT ck_quote_expiry_reminder_before_expiry CHECK (reminded_at < valid_until)
);

COMMENT ON TABLE ordering.quote_expiry_reminder IS 'Quote follow-up A1: the customer was reminded that this revision of the quote, as sent, expires soon. One row per revision, written once with the event that tells them; append-only.';
COMMENT ON COLUMN ordering.quote_expiry_reminder.valid_until IS 'The validity the reminded revision was sent with (ordering.quote.valid_until at that moment).';

CREATE TRIGGER tg_quote_expiry_reminder_append_only BEFORE DELETE OR UPDATE ON ordering.quote_expiry_reminder
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.quote', 'quote_id');
