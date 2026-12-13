-- =============================================================================
-- The print methods a producer can do (design and print plan 2026-12-12, task 3.5; data design c16; KE-HOACH §10.0
-- decision QC). Module: order.
--
-- A producer declares the methods its machines print; a producer with no row here declares nothing and takes every
-- method (PHAN-VIEC-BE-FE "Luật làm việc" 5). A production order is checked line by line against it: a line whose
-- design was approved for a method the producer did not declare is left for another producer's order at draw-up, and
-- refused when a production order carrying it is given to that producer or sent to it.
--
-- The rows are part of the producer: written with it, under its version (the application moves producer.version when
-- only the set changes), and gone with it (ON DELETE CASCADE, though a producer is never deleted). A print method is
-- never deleted while a producer declares it (ON DELETE RESTRICT, ADR-0007 cross-schema foreign key); it is switched
-- INACTIVE instead, and only an ACTIVE one may be declared - the application refuses the rest, since a method's status
-- changes after it was declared and a CHECK cannot read another table.
--
-- No audit columns: the producer's own row carries who changed it and when.
-- =============================================================================

CREATE TABLE ordering.producer_print_method (
    producer_id     uuid NOT NULL,
    print_method_id uuid NOT NULL,
    CONSTRAINT pk_producer_print_method PRIMARY KEY (producer_id, print_method_id),
    CONSTRAINT fk_producer_print_method_producer FOREIGN KEY (producer_id)
        REFERENCES ordering.producer (id) ON DELETE CASCADE,
    CONSTRAINT fk_producer_print_method_method FOREIGN KEY (print_method_id)
        REFERENCES product.print_methods (id) ON DELETE RESTRICT
);

-- "How many producers do this method" (product :: spi PrintMethodProducers, plan §10 V11), and the foreign key's.
CREATE INDEX ix_producer_print_method_method ON ordering.producer_print_method (print_method_id);

COMMENT ON TABLE ordering.producer_print_method IS
    'The print methods a producer can do; none declared means every method (task 3.5, c16).';
