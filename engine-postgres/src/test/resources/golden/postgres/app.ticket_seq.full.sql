CREATE SEQUENCE "app"."ticket_seq"
    AS bigint
    INCREMENT BY 2
    MINVALUE 1
    MAXVALUE 9223372036854775807
    START WITH 5
    CACHE 1
    NO CYCLE;
COMMENT ON SEQUENCE "app"."ticket_seq" IS 'Ticket numbers';
