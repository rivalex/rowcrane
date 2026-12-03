CREATE TABLE `app`.`orders` (
    `id` int unsigned NOT NULL AUTO_INCREMENT,
    `account_id` int unsigned NOT NULL,
    `referrer_id` int unsigned NULL DEFAULT NULL,
    `total` decimal(10,2) NOT NULL,
    PRIMARY KEY (`id` ASC) USING BTREE,
    KEY `fk_orders_account` (`account_id` ASC) USING BTREE,
    KEY `fk_orders_referrer` (`referrer_id` ASC) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci row_format=DYNAMIC;
ALTER TABLE `app`.`orders`
    ADD CONSTRAINT `fk_orders_account` FOREIGN KEY (`account_id`) REFERENCES `app`.`accounts` (`id`) ON UPDATE NO ACTION ON DELETE CASCADE;
ALTER TABLE `app`.`orders`
    ADD CONSTRAINT `fk_orders_referrer` FOREIGN KEY (`referrer_id`) REFERENCES `app`.`accounts` (`id`) ON UPDATE SET NULL ON DELETE NO ACTION;
