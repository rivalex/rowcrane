CREATE SEQUENCE app.orders_order_no_seq
    AS integer;
ALTER SEQUENCE app.orders_order_no_seq OWNED BY app.orders.order_no;
