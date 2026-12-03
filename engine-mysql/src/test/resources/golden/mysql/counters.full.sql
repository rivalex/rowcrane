-- not rendered: triggers
CREATE TABLE `app`.`counters` (
    `id` int NOT NULL,
    `hits` int NOT NULL DEFAULT '0',
    PRIMARY KEY (`id` ASC) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
