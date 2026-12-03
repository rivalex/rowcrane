CREATE TABLE app.accounts (
    id bigint GENERATED ALWAYS AS IDENTITY (INCREMENT BY 5 MINVALUE 10 MAXVALUE 100000 START WITH 100 CACHE 3 CYCLE),
    email text NOT NULL,
    code text COLLATE "C",
    status mood DEFAULT 'ok'::mood NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    score integer DEFAULT 0,
    tag text DEFAULT lower('X'::text),
    CONSTRAINT accounts_pkey PRIMARY KEY (id),
    CONSTRAINT accounts_email_key UNIQUE (email),
    CONSTRAINT accounts_score_check CHECK (score >= 0 AND score <= 1000)
);
CREATE INDEX accounts_email_hash_idx ON app.accounts USING hash (email);
CREATE INDEX accounts_lower_email_idx ON app.accounts (lower(email));
CREATE INDEX "x USING btree (y" ON app.accounts (score);
COMMENT ON TABLE app.accounts IS 'Registered accounts';
COMMENT ON COLUMN app.accounts.email IS 'Login address';
