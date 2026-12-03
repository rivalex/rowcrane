CREATE TABLE accounts (
  id int unsigned NOT NULL AUTO_INCREMENT,
  email varchar(100) CHARACTER SET latin1 COLLATE latin1_bin NOT NULL,
  name varchar(100) NOT NULL COMMENT 'Display name',
  label varchar(30) DEFAULT 'CURRENT_TIMESTAMP',
  quoted varchar(30) DEFAULT 'it''s',
  created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  seen_at datetime(3) DEFAULT CURRENT_TIMESTAMP(3),
  status enum('new','active') NOT NULL DEFAULT 'new',
  tags set('a','b') DEFAULT NULL,
  profile json,
  balance decimal(10,2) NOT NULL DEFAULT 0.00,
  active tinyint(1) NOT NULL DEFAULT 1,
  balance_x2 decimal(12,2) AS (balance * 2) VIRTUAL,
  balance_x3 decimal(12,2) AS (balance * 3) STORED,
  PRIMARY KEY (id),
  UNIQUE KEY uq_accounts_email (email),
  KEY ix_accounts_status_balance (status, balance) COMMENT 'by status',
  KEY ix_accounts_name_prefix (name(10)),
  FULLTEXT KEY ft_accounts_name (name)
) ENGINE=InnoDB COMMENT='Customer accounts';

CREATE TABLE orders (
  id int unsigned NOT NULL AUTO_INCREMENT,
  account_id int unsigned NOT NULL,
  referrer_id int unsigned DEFAULT NULL,
  total decimal(10,2) NOT NULL,
  PRIMARY KEY (id),
  CONSTRAINT fk_orders_account FOREIGN KEY (account_id) REFERENCES accounts (id) ON DELETE CASCADE,
  CONSTRAINT fk_orders_referrer FOREIGN KEY (referrer_id) REFERENCES accounts (id) ON UPDATE SET NULL
) ENGINE=InnoDB ROW_FORMAT=DYNAMIC;

CREATE TABLE counters (
  id int NOT NULL,
  hits int NOT NULL DEFAULT 0,
  PRIMARY KEY (id)
) ENGINE=InnoDB;

CREATE TABLE `1e5` (
  `0x1F` int NOT NULL,
  `0b1` int,
  PRIMARY KEY (`0x1F`)
) ENGINE=InnoDB;

CREATE TABLE sessions (
  id int NOT NULL,
  user_id int NOT NULL,
  seen int NOT NULL,
  token char(8) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uq_sessions_token (token) USING BTREE,
  KEY ix_sessions_user (user_id),
  KEY ix_sessions_seen (seen) USING BTREE
) ENGINE=MEMORY;

CREATE TABLE slugs (
  slug varchar(100) NOT NULL,
  code varchar(20) NOT NULL,
  PRIMARY KEY (slug(10)) COMMENT 'short prefix',
  UNIQUE KEY uq_slugs_code (code(8))
) ENGINE=InnoDB;

CREATE TRIGGER trg_counters_bi BEFORE INSERT ON counters FOR EACH ROW SET NEW.hits = 0;

CREATE VIEW active_accounts AS
  SELECT id, email FROM accounts WHERE active = 1 WITH CASCADED CHECK OPTION;
