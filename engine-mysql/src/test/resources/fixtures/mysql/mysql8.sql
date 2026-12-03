CREATE TABLE products (
  id int NOT NULL AUTO_INCREMENT,
  email varchar(100) NOT NULL,
  price decimal(10,2) NOT NULL,
  token varchar(36) NOT NULL DEFAULT (uuid()),
  hidden_note varchar(50) INVISIBLE,
  PRIMARY KEY (id),
  KEY ix_products_price_desc (price DESC),
  KEY ix_products_email_lower ((lower(email))),
  KEY ix_products_hidden (price, email) INVISIBLE,
  CONSTRAINT products_price_chk CHECK (price >= 0),
  CONSTRAINT products_price_cap_chk CHECK (price < 1000000) NOT ENFORCED
) ENGINE=InnoDB;

CREATE TABLE ranks (
  id int NOT NULL,
  PRIMARY KEY (id DESC)
) ENGINE=InnoDB;
