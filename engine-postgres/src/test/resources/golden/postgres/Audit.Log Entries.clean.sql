CREATE TABLE "Audit"."Log Entries" (
    "EntryId" integer NOT NULL,
    "Message" text,
    CONSTRAINT "Log Entries_pkey" PRIMARY KEY ("EntryId")
);
COMMENT ON TABLE "Audit"."Log Entries" IS 'Audit trail';
COMMENT ON COLUMN "Audit"."Log Entries"."Message" IS 'Free text';
