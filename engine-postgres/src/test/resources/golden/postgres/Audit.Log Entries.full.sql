CREATE TABLE "Audit"."Log Entries" (
    "EntryId" integer NOT NULL,
    "Message" text COLLATE "pg_catalog"."default",
    CONSTRAINT "Log Entries_pkey" PRIMARY KEY ("EntryId") NOT DEFERRABLE
);
COMMENT ON TABLE "Audit"."Log Entries" IS 'Audit trail';
COMMENT ON COLUMN "Audit"."Log Entries"."Message" IS 'Free text';
