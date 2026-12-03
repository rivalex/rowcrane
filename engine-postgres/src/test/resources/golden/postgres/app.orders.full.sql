CREATE TABLE "app"."orders" (
    "order_no" integer DEFAULT nextval('app.orders_order_no_seq'::regclass) NOT NULL,
    "account_id" bigint NOT NULL,
    "price" numeric(10,2) NOT NULL,
    "qty" integer NOT NULL,
    "total" numeric GENERATED ALWAYS AS (price * (qty)::numeric) STORED,
    CONSTRAINT "orders_pkey" PRIMARY KEY ("order_no") NOT DEFERRABLE
);
ALTER TABLE "app"."orders"
    ADD CONSTRAINT "orders_account_fk" FOREIGN KEY ("account_id") REFERENCES "app"."accounts" ("id") ON UPDATE NO ACTION ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX orders_open_idx ON app.orders USING btree (account_id) WHERE (qty > 0);
