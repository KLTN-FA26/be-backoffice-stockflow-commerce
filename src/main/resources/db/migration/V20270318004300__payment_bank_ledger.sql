-- =============================================================================
-- The bank ledger, "Sổ dòng tiền" (owner decision 2026-12-05): the balance the Accountant types, and who may read it.
--
-- payment.bank_opening_balance: the balance of the company account at the START of a day, typed from the bank statement.
-- The system holds no money books (15 BR-06); this one figure is what turns the bank's movements (V20270318004200) into
-- balances. One entry per (account, day); entering the same day again replaces it.
--
-- payment-bank-ledger (VIEW_PAGE, READ, EXPORT, UPDATE) for the Accountant and the System Admin. Every role that gained a
-- grant advances app_role.version once (ADR-0008).
-- =============================================================================

CREATE TABLE payment.bank_opening_balance (
    id uuid NOT NULL,
    account_number character varying(32) NOT NULL,
    balance_on date NOT NULL,
    balance numeric(19,4) NOT NULL,
    note character varying(500),
    entered_by uuid NOT NULL,
    entered_at timestamp with time zone NOT NULL,
    version bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone NOT NULL,
    created_by character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_bank_opening_balance PRIMARY KEY (id),
    CONSTRAINT fk_bank_opening_balance_entered_by FOREIGN KEY (entered_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_bank_opening_balance_account CHECK (btrim(account_number) <> ''),
    CONSTRAINT ck_bank_opening_balance_whole CHECK (balance = trunc(balance)),
    CONSTRAINT ck_bank_opening_balance_note CHECK (note IS NULL OR btrim(note) <> '')
);

COMMENT ON TABLE payment.bank_opening_balance IS
    'The balance of the company bank account at the START of a day, as the Accountant typed it from the bank statement '
    '(owner decision 2026-12-05): the starting point of the bank ledger. One per (account, day); typing the day again '
    'replaces it and keeps who and when.';
COMMENT ON COLUMN payment.bank_opening_balance.balance_on IS
    'The Asia/Ho_Chi_Minh day whose first moment the balance is of.';
COMMENT ON COLUMN payment.bank_opening_balance.entered_by IS 'Who typed the figure now held (the latest entry for the day).';

CREATE UNIQUE INDEX uk_bank_opening_balance_day ON payment.bank_opening_balance (account_number, balance_on);

-- ---- permissions -----------------------------------------------------------------------------------------------------

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'payment-bank-ledger:VIEW_PAGE', 'payment-bank-ledger', 'VIEW_PAGE',
        'Open the bank ledger page', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'payment-bank-ledger:READ', 'payment-bank-ledger', 'READ',
        'Read the bank ledger, its checks and the opening balances', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'payment-bank-ledger:EXPORT', 'payment-bank-ledger', 'EXPORT',
        'Export the bank ledger of a period as Excel', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'payment-bank-ledger:UPDATE', 'payment-bank-ledger', 'UPDATE',
        'Enter the bank balance at the start of a day', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH wanted (role_code, permission_code) AS (
    VALUES ('ACCOUNTANT',   'payment-bank-ledger:VIEW_PAGE'),
           ('ACCOUNTANT',   'payment-bank-ledger:READ'),
           ('ACCOUNTANT',   'payment-bank-ledger:EXPORT'),
           ('ACCOUNTANT',   'payment-bank-ledger:UPDATE'),
           ('SYSTEM_ADMIN', 'payment-bank-ledger:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'payment-bank-ledger:READ'),
           ('SYSTEM_ADMIN', 'payment-bank-ledger:EXPORT'),
           ('SYSTEM_ADMIN', 'payment-bank-ledger:UPDATE')
), granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM wanted w
      JOIN identity.app_role r ON r.code = w.role_code AND r.is_system
      JOIN identity.permission p ON p.code = w.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
