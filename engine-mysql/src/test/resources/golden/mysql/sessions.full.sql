CREATE TABLE `app`.`sessions` (
    `id` int NOT NULL,
    `user_id` int NOT NULL,
    `seen` int NOT NULL,
    `token` char(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    PRIMARY KEY (`id`) USING HASH,
    UNIQUE KEY `uq_sessions_token` (`token` ASC) USING BTREE,
    KEY `ix_sessions_seen` (`seen` ASC) USING BTREE,
    KEY `ix_sessions_user` (`user_id`) USING HASH
) ENGINE=MEMORY DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
