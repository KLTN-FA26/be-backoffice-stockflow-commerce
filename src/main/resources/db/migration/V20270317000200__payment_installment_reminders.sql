-- This generated reminder anchor cannot leak into financial overdue: due_date and its SQL function are untouched.
ALTER TABLE payment.installment ADD COLUMN remind_from date GENERATED ALWAYS AS (
    CASE WHEN milestone = 'BEFORE_DELIVERY' AND reached_at IS NOT NULL
         THEN (reached_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + 3 END
) STORED;

CREATE TABLE payment.installment_reminder (
    id uuid PRIMARY KEY,
    installment_id uuid NOT NULL REFERENCES payment.installment(id),
    kind varchar(32) NOT NULL,
    due_date date NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uk_installment_reminder UNIQUE (installment_id, kind, due_date),
    CONSTRAINT ck_installment_reminder_kind CHECK (
        kind IN ('THREE_DAYS_BEFORE', 'ON_DATE', 'ONE_DAY_OVERDUE', 'SEVEN_DAYS_OVERDUE'))
);

-- Existing fee items retain their agreed dates. New items get three days; zero remains valid for history.
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_fee_item;
ALTER TABLE payment.installment ADD CONSTRAINT ck_installment_fee_item CHECK (
    (milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')) = (contract_installment_id IS NULL)
    AND (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
         OR (due_days IN (0, 3) AND reached_at IS NOT NULL AND delivery_batch_id IS NULL AND reduced_amount = 0
             AND (status <> 'CANCELLED' OR milestone IN ('ADDRESS_CHANGE_FEE', 'FAILED_TRIP_FEE')))));
