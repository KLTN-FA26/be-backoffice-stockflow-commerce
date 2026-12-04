-- A project quote request names where its goods go (flow audit 2026-12-03 §3, decisions 9.2 and Q3; kltn-docs 12
-- BR-25 as changed): one open request per project AND delivery address, so that a customer delivering one project to
-- two sites asks two quotes, each with its own freight, and asking again for the same site adds to the one already
-- open. The request's address is what the quote drawn from it starts with.
--
-- What this adds to design.design_project_quote_request:
--   * delivery_address_id: a SHIPPING address of the project's customer, or NULL - the customer had no address when
--     asking, or deleted it since (ON DELETE SET NULL: deleting an address from the book never fails because a request
--     named it);
--   * address_key: the unique key "project + address" - the address asked for, or the zero UUID when there was none.
--     A column of its own because the FK's SET NULL would otherwise bring two requests of one project to the same NULL
--     and make deleting the address fail on the unique index. It is set once and never changes.
--
-- Every request open today is the one request its project had (uk_design_project_quote_request_open), so the zero key
-- every existing row takes collides with nothing.
--
-- The rules the table now says:
--   * ck_design_project_quote_request_address_key: an address named is the key;
--   * uk_design_project_quote_request_open_address: one OPEN request per project and key (replaces
--     uk_design_project_quote_request_open);
--   * tg_design_project_quote_request_address: the address is a SHIPPING address of the project's customer; with none
--     the key is the zero UUID; the key never changes, and the address changes only to NULL (the FK's SET NULL).

ALTER TABLE design.design_project_quote_request
    ADD COLUMN delivery_address_id uuid,
    ADD COLUMN address_key uuid NOT NULL DEFAULT '00000000-0000-0000-0000-000000000000';

ALTER TABLE design.design_project_quote_request
    ADD CONSTRAINT fk_design_project_quote_request_address FOREIGN KEY (delivery_address_id)
        REFERENCES customer.address (id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_design_project_quote_request_address_key
        CHECK (delivery_address_id IS NULL OR address_key = delivery_address_id);

DROP INDEX design.uk_design_project_quote_request_open;
CREATE UNIQUE INDEX uk_design_project_quote_request_open_address
    ON design.design_project_quote_request (project_id, address_key) WHERE status = 'OPEN';
CREATE INDEX ix_design_project_quote_request_address ON design.design_project_quote_request (delivery_address_id)
    WHERE delivery_address_id IS NOT NULL;

COMMENT ON COLUMN design.design_project_quote_request.delivery_address_id IS
    'Flow audit 2026-12-03 §3: the SHIPPING address of the project''s customer the goods go to; NULL when the customer '
    'had none, or deleted it since (ON DELETE SET NULL)';
COMMENT ON COLUMN design.design_project_quote_request.address_key IS
    'Flow audit 2026-12-03 §3: the address asked for, or the zero UUID with none; one OPEN request per project and key '
    '(uk_design_project_quote_request_open_address); never changes';
COMMENT ON COLUMN design.design_project_quote_request.status IS
    'OPEN until the sales staff close it as answered; one OPEN request per project and delivery address '
    '(uk_design_project_quote_request_open_address): asking again for that address while it is open adds to it.';

CREATE OR REPLACE FUNCTION design.check_quote_request_address() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    owner uuid;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.address_key IS DISTINCT FROM OLD.address_key THEN
            RAISE EXCEPTION 'tg_design_project_quote_request_address: request % keeps its address key', OLD.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_project_quote_request_address';
        END IF;
        IF NEW.delivery_address_id IS NOT DISTINCT FROM OLD.delivery_address_id OR NEW.delivery_address_id IS NULL THEN
            -- Unchanged, or the address deleted from the book (the FK's SET NULL).
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'tg_design_project_quote_request_address: request % keeps the address it was asked for', OLD.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_project_quote_request_address';
    END IF;
    IF NEW.delivery_address_id IS NULL THEN
        IF NEW.address_key <> '00000000-0000-0000-0000-000000000000'::uuid THEN
            RAISE EXCEPTION 'tg_design_project_quote_request_address: request % names no address, its key is the zero UUID',
                    NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_project_quote_request_address';
        END IF;
        RETURN NEW;
    END IF;
    SELECT p.customer_id INTO owner FROM design.design_project p WHERE p.id = NEW.project_id;
    IF NOT EXISTS (SELECT 1 FROM customer.address a
                    WHERE a.id = NEW.delivery_address_id AND a.customer_id = owner AND a.type = 'SHIPPING') THEN
        RAISE EXCEPTION 'tg_design_project_quote_request_address: address % is not a SHIPPING address of the customer of project %',
                NEW.delivery_address_id, NEW.project_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_project_quote_request_address';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_design_project_quote_request_address
    BEFORE INSERT OR UPDATE OF delivery_address_id, address_key ON design.design_project_quote_request
    FOR EACH ROW EXECUTE FUNCTION design.check_quote_request_address();
