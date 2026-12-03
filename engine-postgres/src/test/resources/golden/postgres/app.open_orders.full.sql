CREATE VIEW "app"."open_orders" AS
SELECT order_no,
    account_id
   FROM app.orders
  WHERE qty > 0;
COMMENT ON VIEW "app"."open_orders" IS 'Orders still open';
