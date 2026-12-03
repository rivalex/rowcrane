CREATE TABLE app.products (
    id int NOT NULL AUTO_INCREMENT,
    email varchar(100) NOT NULL,
    price decimal(10,2) NOT NULL,
    token varchar(36) NOT NULL DEFAULT (uuid()),
    hidden_note varchar(50) INVISIBLE,
    PRIMARY KEY (id),
    KEY ix_products_email_lower ((lower(`email`))),
    KEY ix_products_hidden (price, email) INVISIBLE,
    KEY ix_products_price_desc (price DESC),
    CONSTRAINT products_price_cap_chk CHECK (`price` < 1000000) NOT ENFORCED,
    CONSTRAINT products_price_chk CHECK (`price` >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
