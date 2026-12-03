CREATE TABLE app.slugs (
    slug varchar(100) NOT NULL,
    code varchar(20) NOT NULL,
    PRIMARY KEY (slug(10)) COMMENT 'short prefix',
    UNIQUE KEY uq_slugs_code (code(8))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
