# Agent Exporter

A NeoForge 1.21.1 mod that exports a modpack's game data into one SQLite database, so an agent (or a person with
`sqlite3`) can design an FTB Quests book from the game as it actually runs: recipes **after** KubeJS, JEI's view of
every recipe and machine, loot tables, advancements, worldgen, mob spawns, plus a progression analysis (crafting tier,
cheapest paths, milestone and exotic-item candidates).

## Use
1. Build: `./gradlew build` → `build/libs/agentexporter-<version>.jar` (sqlite-jdbc is bundled via Jar-in-Jar).
2. Put the jar in the pack instance's `mods/`, open a singleplayer world, run `/agentexport`.
   - Server pass (recipes, loot, advancements, tags, worldgen, entities) runs at once; the JEI pass then runs in
     time slices on the client (progress in the action bar); the database is written on a background thread.
   - `/agentexport server` skips the client/JEI pass; `/agentexport analyze` re-runs only the analysis.
3. Output: `<game dir>/agentexporter/export.sqlite` and a `README.md` next to it with the schema and example queries
   (also inside the DB: `SELECT * FROM _doc`).

Headless: set `autoExportOnServerStart` (+ `haltAfterAutoExport`) in `config/agentexporter-common.toml` and start a
dedicated server; this gives everything except the JEI pass.

## Layout
- `export/ServerPass` – server-side data; `export/json/*` – JSON walkers (registry refs, recipe I/O fallback, loot
  probabilities); `client/*` – creative tabs + JEI pass (`JeiCapture` is the `@JeiPlugin`).
- `db/Schema` – every table/view with its documentation (source of the DDL, `_doc` and the generated README).
- `analysis/Analysis` – tier computation over the AND/OR recipe graph (pure JDBC).
- `mixin/*` – accessors for NeoForge's package-private global loot modifier manager.
- `gametest/ExportTests` – `./gradlew runGameTestServer` exports the vanilla game and checks the database
  (left at `run/agentexporter-test/export.sqlite`).
