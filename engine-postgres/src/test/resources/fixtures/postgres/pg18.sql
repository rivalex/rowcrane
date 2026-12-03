-- PostgreSQL 18 only: virtual generated columns.
CREATE SCHEMA v18;

CREATE TABLE v18.items (
    price numeric NOT NULL,
    qty integer NOT NULL,
    total numeric GENERATED ALWAYS AS (price * qty) VIRTUAL
);
