CREATE TABLE `app`.`products` (
    `id` int NOT NULL AUTO_INCREMENT,
    `email` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    `price` decimal(10,2) NOT NULL,
    `token` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT (uuid()),
    `hidden_note` varchar(50) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL DEFAULT NULL INVISIBLE,
    PRIMARY KEY (`id` ASC) USING BTREE,
    KEY `ix_products_email_lower` ((lower(`email`)) ASC) USING BTREE,
    KEY `ix_products_hidden` (`price` ASC, `email` ASC) USING BTREE INVISIBLE,
    KEY `ix_products_price_desc` (`price` DESC) USING BTREE,
    CONSTRAINT `products_price_cap_chk` CHECK (`price` < 1000000) NOT ENFORCED,
    CONSTRAINT `products_price_chk` CHECK (`price` >= 0) ENFORCED
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
