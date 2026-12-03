# Rowcrane

Free, open-source (Apache 2.0) plugin for JetBrains DataGrip and IntelliJ IDEA Ultimate that adds what DataGrip
lacks, for PostgreSQL and MySQL:

1. **Sync Data** between two databases of the same engine: compare, preview every change, then apply only what the
   preview shows, with an undo script for every apply. Saved sync profiles per project.
2. **Quick Compare** of the tables with the same name in two databases: row counts, and the differing rows between
   databases of the same engine. Read-only.
3. **Dump and Restore** of a whole database or of chosen tables, gzip-compressed engine SQL, with real progress.
   Restore into a new database, an empty one, or replace chosen tables after a backup of them.
4. **Structure (DDL) side panel**, clean and complete, updated on selection.
5. **Environment tags** (local, development, staging, production) with colours in the database tree; production
   targets ask for stronger confirmations.

**Documentation: [rivalex.github.io/rowcrane](https://rivalex.github.io/rowcrane/)**

## Requirements

- DataGrip or IntelliJ IDEA Ultimate 2026.2 (build 262) or later.
- PostgreSQL or MySQL. Tested with PostgreSQL 14, 16, 17 and 18, and MySQL 5.7, 8.0 and 8.4.

## Install

From the IDE: **Settings > Plugins > Marketplace**, search for **Rowcrane**, install, restart.

From a file: download `rowcrane-<version>.zip` from the [releases](https://github.com/rivalex/rowcrane/releases),
then **Settings > Plugins >** gear icon **> Install Plugin from Disk...**, choose the zip, restart.

## Use

Every action is in the **Rowcrane** menu of the main menu bar and in the right-click menu of the database tree.
Select a data source, database, schema or tables first.

| Action | Shortcut (macOS) | What it does |
|---|---|---|
| Sync Data | Cmd Shift Y, S | Four steps: Source (or a saved profile), Target, Tables, Options. Compare opens the preview in the Rowcrane tool window; Apply writes only the previewed changes, after a confirmation. |
| Quick Compare | - | Choose side A and side B, then Compare. Read-only; the result opens in the Rowcrane tool window with filters and a masked CSV export. |
| Dump Database | Cmd Shift Y, D | Three steps: Source, Tables, File. Writes a `.sql.gz` file readable by the engine's own tools. |
| Restore Database | Cmd Shift Y, R | Three steps: Dump, Target, Check. The check runs before anything is written; replace mode backs up the replaced tables in `~/.rowcrane/backups`. |
| Set Environment | Cmd Shift Y, E | Tags a data source as local, development, staging or production. |

On Windows and Linux use Ctrl instead of Cmd. Read-only data sources are never written to.

### Saved sync profiles

On the Options step of Sync Data, **Save as Profile...** stores the source, target, operations and the choices of every
included table (match key, excluded columns, kept target values) under a name. On the Source step the **Profile**
list loads it again; anything that no longer exists is left out and listed. Profiles live in the project's
`.idea/workspace.xml`, on this machine only, and hold no rows, values or credentials.

## Development

- JDK 25 (downloaded automatically by the Gradle toolchain when missing).
- Run the plugin in a sandboxed DataGrip: `./gradlew :plugin:runIde`
- Tests: `./gradlew test` (the engine tests start PostgreSQL and MySQL with Testcontainers: Docker or OrbStack must
  be running).
- Plugin Verifier: `./gradlew :plugin:verifyPlugin`

## Modules

| Module | Responsibility |
|---|---|
| `engine-core` | Domain model, rules and ports, pure Kotlin, no IntelliJ dependency |
| `engine-postgres` | PostgreSQL dump, restore and sync |
| `engine-mysql` | MySQL dump, restore and sync |
| `plugin` | Thin IntelliJ integration layer |

## License

Apache License 2.0. Third-party notices in `THIRD-PARTY-NOTICES.md`.
