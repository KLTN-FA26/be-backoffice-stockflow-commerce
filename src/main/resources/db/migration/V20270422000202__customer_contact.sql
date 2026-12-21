-- The people Sales deal with at a customer company: several per company, one of them the primary contact.
--
-- customer.customer keeps its own e-mail and phone unchanged: the e-mail is what the portal account signs in with and
-- what an invitation, a reset link or a contract signing code is sent to, so a contact list edited by Sales must never
-- move it. The contacts are who to call; the primary one is who to call first. Existing customers get one primary
-- contact from what they already hold (the portal account's name, else the company's, and the customer's e-mail and
-- phone), so nothing that showed one contact shows none.
--
-- Rules, stated again in CustomerContact / CustomerContacts: a name; a phone or an e-mail; at most one primary per
-- customer (uk_customer_contact_primary), and exactly one whenever the customer has any contact
-- (tg_customer_contact_one_primary, deferred to commit so moving the mark is two plain updates).

CREATE TABLE customer.customer_contact (
    id uuid NOT NULL,
    customer_id uuid NOT NULL,
    full_name character varying(200) NOT NULL,
    job_title character varying(100),
    phone character varying(32),
    email character varying(320),
    note character varying(1000),
    is_primary boolean DEFAULT false NOT NULL,
    version bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    created_by character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_customer_contact PRIMARY KEY (id),
    CONSTRAINT fk_customer_contact_customer FOREIGN KEY (customer_id) REFERENCES customer.customer(id) ON DELETE CASCADE,
    CONSTRAINT ck_customer_contact_name CHECK (btrim(full_name) <> ''),
    CONSTRAINT ck_customer_contact_reachable CHECK (phone IS NOT NULL OR email IS NOT NULL),
    CONSTRAINT ck_customer_contact_phone CHECK (phone IS NULL OR phone ~ '^\+?[0-9][0-9 .()-]{5,30}$'),
    CONSTRAINT ck_customer_contact_email CHECK (email IS NULL OR email ~ '^[^@\s]+@[^@\s]+\.[^@\s]+$'),
    CONSTRAINT ck_customer_contact_job_title CHECK (job_title IS NULL OR btrim(job_title) <> ''),
    CONSTRAINT ck_customer_contact_note CHECK (note IS NULL OR btrim(note) <> '')
);

CREATE UNIQUE INDEX uk_customer_contact_primary ON customer.customer_contact (customer_id) WHERE is_primary;
CREATE INDEX ix_customer_contact_customer ON customer.customer_contact (customer_id);

COMMENT ON TABLE customer.customer_contact IS
    'People to deal with at a customer company; one primary. The customer''s own e-mail (sign-in) is not one of them.';

CREATE FUNCTION customer.assert_customer_contact_one_primary() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    affected uuid := CASE WHEN TG_OP = 'DELETE' THEN OLD.customer_id ELSE NEW.customer_id END;
    contacts integer;
    primaries integer;
BEGIN
    SELECT count(*), count(*) FILTER (WHERE is_primary) INTO contacts, primaries
    FROM customer.customer_contact WHERE customer_id = affected;
    IF contacts > 0 AND primaries <> 1 THEN
        RAISE EXCEPTION 'customer % has % contacts and % primary; exactly one must be primary',
            affected, contacts, primaries USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER tg_customer_contact_one_primary
    AFTER INSERT OR UPDATE OR DELETE ON customer.customer_contact
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION customer.assert_customer_contact_one_primary();

-- Every existing customer starts with its one contact, the primary. A phone the new rule would refuse is left out
-- (the e-mail alone makes the contact reachable; customer.customer still holds the phone as it was).
INSERT INTO customer.customer_contact (id, customer_id, full_name, phone, email, is_primary, created_at, created_by)
SELECT gen_random_uuid(), c.id,
       left(coalesce(nullif(btrim(u.full_name), ''), c.full_name), 200),
       CASE WHEN c.phone ~ '^\+?[0-9][0-9 .()-]{5,30}$' THEN c.phone END,
       CASE WHEN c.email ~ '^[^@\s]+@[^@\s]+\.[^@\s]+$' THEN c.email END,
       true, now(), 'V20270422000202'
FROM customer.customer c
LEFT JOIN identity.app_user u ON u.id = c.user_id
WHERE (c.phone ~ '^\+?[0-9][0-9 .()-]{5,30}$' OR c.email ~ '^[^@\s]+@[^@\s]+\.[^@\s]+$');
