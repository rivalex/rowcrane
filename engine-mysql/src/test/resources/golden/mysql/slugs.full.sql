CREATE TABLE `app`.`slugs` (
    `slug` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    `code` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    PRIMARY KEY (`slug`(10) ASC) USING BTREE COMMENT 'short prefix',
    UNIQUE KEY `uq_slugs_code` (`code`(8) ASC) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
