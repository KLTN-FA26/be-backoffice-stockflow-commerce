-- Self-service password reset for storefront customers.
--
-- One row per reset e-mail. The link carries an account id and 256 random bits; only the SHA-256 digest of the
-- whole value is stored, so a database read never yields a working link (the same shape as
-- identity.portal_invitation). A link ends exactly one way: consumed by the reset, or revoked when a newer one is
-- sent. At most one is open per account at a time, which is what makes a newer e-mail kill the older link.
-- PasswordResetLink states the same rules in Java.

CREATE TABLE identity.password_reset_link (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    token_digest character(64) NOT NULL,
    issued_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    consumed_at timestamp with time zone,
    revoked_at timestamp with time zone,
    version bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    created_by character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_password_reset_link PRIMARY KEY (id),
    CONSTRAINT uk_password_reset_link_digest UNIQUE (token_digest),
    CONSTRAINT fk_password_reset_link_user FOREIGN KEY (user_id) REFERENCES identity.app_user(id)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_password_reset_link_digest CHECK (token_digest ~ '^[0-9a-f]{64}$'),
    -- A reset link is short-lived by design: at most a day.
    CONSTRAINT ck_password_reset_link_lifetime CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '1 day'),
    CONSTRAINT ck_password_reset_link_consumed CHECK (consumed_at IS NULL OR (consumed_at >= issued_at AND consumed_at < expires_at)),
    CONSTRAINT ck_password_reset_link_revoked CHECK (revoked_at IS NULL OR revoked_at >= issued_at),
    CONSTRAINT ck_password_reset_link_one_end CHECK (consumed_at IS NULL OR revoked_at IS NULL)
);

CREATE UNIQUE INDEX uk_password_reset_link_open ON identity.password_reset_link (user_id)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;
CREATE INDEX ix_password_reset_link_user ON identity.password_reset_link (user_id, issued_at);

COMMENT ON TABLE identity.password_reset_link IS
    'Self-service password reset links of storefront customer accounts. Stores the token digest, never the token.';
