CREATE SEQUENCE "app"."orders_order_no_seq"
    AS integer
    INCREMENT BY 1
    MINVALUE 1
    MAXVALUE 2147483647
    START WITH 1
    CACHE 1
    NO CYCLE;
ALTER SEQUENCE "app"."orders_order_no_seq" OWNED BY "app"."orders"."order_no";
