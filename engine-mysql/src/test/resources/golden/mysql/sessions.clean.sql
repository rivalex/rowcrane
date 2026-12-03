CREATE TABLE app.sessions (
    id int NOT NULL,
    user_id int NOT NULL,
    seen int NOT NULL,
    token char(8) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_sessions_token (token) USING BTREE,
    KEY ix_sessions_seen (seen) USING BTREE,
    KEY ix_sessions_user (user_id)
) ENGINE=MEMORY DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
