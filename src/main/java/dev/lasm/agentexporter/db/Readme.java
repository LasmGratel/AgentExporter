package dev.lasm.agentexporter.db;

/** The README written next to the database: how to query it, then every table and view from {@link Schema}. */
final class Readme {
    static String render(String dbName) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                # Agent Exporter database

                `%1$s` is a SQLite database of this modpack's game data, exported by `/agentexport` from a running
                game (recipes after KubeJS, JEI's recipe view, loot, advancements, worldgen, entities) plus a
                progression analysis. Every table and column is also documented inside the database:
                `SELECT * FROM _doc WHERE object = 'recipes';`

                Query with `sqlite3 %1$s` or Python's `sqlite3` module. Re-run only the analysis in game with
                `/agentexport analyze`.

                ## Model
                - **resources**: items, fluids, chemicals, ... One row per (kind, id, components).
                - **recipes** -> **recipe_slots** -> **slot_options**: all input slots are required, and the options of
                  one slot are alternatives. A slot with `tag` set accepts any member of that tag (see `tags`).
                  `source='jei'` rows have the machine (`categories`, `category_catalysts`) and supersede the
                  `source='server'` row with `pk = server_pk`.
                - **loot_tables** -> **loot_drops** (rough probabilities), **loot_modifiers** (NeoForge GLMs).
                - **advancements** + **advancement_refs** (what each criterion asks for).
                - **dimensions, biomes, structures, spawns, worldgen_blocks, entities**: the adventure side.
                - **resource_stats**: `tier` = crafting depth from raw resources, plus `producers`, `consumers`,
                  `loot_probability`, `boss_drop`. **best_inputs** + `v_best_edges` give a cheapest path.
                  **mod_stats** gives each mod's tier spread.

                ## Example queries
                ```sql
                -- Find an item
                SELECT pk, id, name, tier, producers, consumers FROM v_items WHERE name LIKE '%%steel%%';

                -- How is it made? (machine + inputs)
                SELECT p.recipe_pk, p.type, s.role, s.tag, r.id, o.amount
                FROM v_producers p JOIN recipe_slots s ON s.recipe_pk = p.recipe_pk
                LEFT JOIN slot_options o ON o.slot_pk = s.pk LEFT JOIN resources r ON r.pk = o.resource_pk
                WHERE p.resource = 'mekanism:ingot_steel' ORDER BY p.recipe_pk, s.idx;

                -- Machines for a category
                SELECT c.uid, c.title, r.id FROM categories c JOIN category_catalysts k ON k.category_uid = c.uid
                JOIN resources r ON r.pk = k.resource_pk WHERE c.uid LIKE 'mekanism:%%';

                -- Cheapest crafting path (tree) to an item
                WITH RECURSIVE path(pk, depth) AS (
                  SELECT pk, 0 FROM resources WHERE id = 'minecraft:beacon' AND components = ''
                  UNION SELECT e.input_pk, depth + 1 FROM v_best_edges e JOIN path ON e.output_pk = path.pk WHERE depth < 30)
                SELECT DISTINCT e.output, e.output_tier, e.recipe_type, e.role, e.input, e.input_tier
                FROM path JOIN v_best_edges e ON e.output_pk = path.pk ORDER BY e.output_tier DESC;

                -- Milestone candidates: mid-tier items used by many recipes
                SELECT id, name, tier, consumers FROM v_items WHERE tier BETWEEN 3 AND 8 ORDER BY consumers DESC LIMIT 50;

                -- Exotic collection candidates (and items whose source the export can't see)
                SELECT * FROM v_exotic LIMIT 100;
                SELECT * FROM v_unobtainable WHERE mod NOT IN ('minecraft');

                -- Where an item drops
                SELECT d.table_id, t.kind, t.owner, d.probability FROM loot_drops d JOIN loot_tables t ON t.id = d.table_id
                JOIN resources r ON r.pk = d.resource_pk WHERE r.id = 'minecraft:nether_star';

                -- Advancements that ask for a structure, dimension or entity (FTB Quests advancement tasks)
                SELECT a.id, a.title, r.registry, r.ref_id FROM advancement_refs r JOIN advancements a ON a.id = r.advancement_id
                WHERE r.registry IN ('worldgen/structure', 'dimension', 'entity_type') AND a.frame IS NOT NULL;

                -- Order chapters: tier spread per mod
                SELECT * FROM mod_stats WHERE reachable > 0 ORDER BY median_tier;
                ```

                ## Caveats
                - Tiers count steps, not cost: a recipe is as deep as its deepest input plus one; amounts are ignored.
                - Tier 0 means "found in the world": drops of worldgen blocks, any entity/chest/fishing/archaeology
                  loot (including mobs that must be summoned), loot-modifier items and JEI recipes without inputs.
                - Loot probabilities ignore conditions other than random chance (looting, killed_by_player, tools).
                  LootJS or other code-driven loot changes aren't visible, nor drops made in code (the Wither's
                  nether star): such items land in `v_unobtainable`. With JEI + Just Enough Resources installed, JER's
                  mob/dungeon categories fill many of these gaps.
                - Server recipes whose classes hide their I/O are read from their JSON (`confidence = 'json'`).

                """.formatted(dbName));
        sb.append("## Tables\n");
        for (Schema.Table t : Schema.TABLES.values()) {
            sb.append("\n### ").append(t.name()).append("\n").append(t.doc()).append("\n\n| column | type | description |\n|---|---|---|\n");
            for (Schema.Column c : t.columns())
                sb.append("| ").append(c.name()).append(" | ").append(c.type()).append(" | ").append(c.doc().replace("|", "\\|")).append(" |\n");
        }
        sb.append("\n## Views\n");
        for (Schema.View v : Schema.VIEWS) sb.append("\n### ").append(v.name()).append("\n").append(v.doc()).append("\n```sql\n").append(v.sql()).append("\n```\n");
        return sb.toString();
    }

    private Readme() {}
}
