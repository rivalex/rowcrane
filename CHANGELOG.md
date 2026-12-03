# Changelog

## 0.2.0

- Quick Compare: compares the tables with the same name in two databases (data sources picked as side A and side B,
  any supported engine). It compares the number of rows and, between databases of the same engine, the rows of the
  tables with the same primary key, and lists the differing rows with their values. It is read-only: nothing is
  written, and both sides are read in a read-only snapshot. Between different engines only the number of rows is
  compared; tables without a primary key, or with a different one, get counts only. The result opens in a tab of the
  Rowcrane tool window with filters, Compare Again and a CSV export that masks values by the rules in the settings.
- Settings: the values masked in the CSV exports are a list of rules in Settings > Tools > Rowcrane; the defaults
  mask what 0.1.1 masked. When a rule matches a column of the key, the key of the row is masked too. A rule whose
  table or column holds a tab or a line break is refused when the settings are applied.
- Sync Data: the panes of the preview are divided by thin splitters and the summary gets more room.
- Structure (DDL) panel: a database, schema or other object that has no DDL of its own now says to select a table,
  view or sequence; a leftover diagnostic line at the bottom of the panel is gone.

## 0.1.1

- Sync Data: a table whose foreign key references the table itself (a parent_id column) no longer stops the compare
  with "Foreign keys form a cycle". Its rows are inserted parents first and deleted children first. A cycle between
  two or more tables still stops the sync. On MySQL a row that references itself cannot be deleted (InnoDB limit).
- Sync Data: the CSV export masks secrets (passwords, tokens, 2FA secrets and recovery codes, credentials, payloads,
  cache values, job batch options, whole session rows) as `[masked]`; the sync itself still writes the real values.
- Sync Data: the notification of a saved profile shows the name as typed ("-->" was shown as "--&gt;").

## 0.1.0

First release.

- Sync Data between two PostgreSQL or two MySQL databases: four-step wizard, preview of every change, apply bound
  to the preview, saved sync profiles per project.
- Dump of a whole database or of chosen tables to gzip-compressed engine SQL, as a three-step wizard.
- Restore into a new database, an empty database, or replacing chosen tables after a backup, as a three-step wizard
  with a check before anything is written.
- Structure (DDL) side panel.
- Environment tags with colours in the database tree; stronger confirmations on production.
