CREATE TABLE "app"."order_items" (
    "order_no" integer NOT NULL,
    "line_no" integer NOT NULL,
    "note" text COLLATE "pg_catalog"."default",
    CONSTRAINT "order_items_pkey" PRIMARY KEY ("order_no", "line_no") NOT DEFERRABLE
);
ALTER TABLE "app"."order_items"
    ADD CONSTRAINT "order_items_order_fk" FOREIGN KEY ("order_no") REFERENCES "app"."orders" ("order_no") ON UPDATE RESTRICT ON DELETE SET NULL NOT DEFERRABLE;
