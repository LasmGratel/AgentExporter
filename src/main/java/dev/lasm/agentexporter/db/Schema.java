package dev.lasm.agentexporter.db;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The export database schema: every table with its documentation. This is the single source of truth for the DDL,
 * for the {@code _doc} table inside the database and for the generated README next to it.
 */
public final class Schema {
    public record Column(String name, String type, String doc) {}

    public record Table(String name, String doc, List<Column> columns, List<String> constraints, List<String> indexes) {
        public int indexOf(String column) {
            for (int i = 0; i < columns.size(); i++) if (columns.get(i).name().equals(column)) return i;
            throw new IllegalArgumentException(name + " has no column " + column);
        }

        String ddl() {
            StringBuilder sb = new StringBuilder("CREATE TABLE ").append(name).append(" (\n");
            List<String> parts = new ArrayList<>();
            for (Column c : columns) parts.add("  " + c.name() + " " + c.type());
            for (String k : constraints) parts.add("  " + k);
            sb.append(String.join(",\n", parts)).append("\n)");
            return sb.toString();
        }

        String insertSql() {
            return "INSERT INTO " + name + " VALUES (" + "?,".repeat(columns.size() - 1) + "?)";
        }
    }

    public record View(String name, String doc, String sql) {}

    public static final Map<String, Table> TABLES = new LinkedHashMap<>();
    public static final List<View> VIEWS = new ArrayList<>();

    private static Builder table(String name, String doc) {
        return new Builder(name, doc);
    }

    private static final class Builder {
        final String name, doc;
        final List<Column> cols = new ArrayList<>();
        final List<String> constraints = new ArrayList<>();
        final List<String> indexes = new ArrayList<>();

        Builder(String name, String doc) {
            this.name = name;
            this.doc = doc;
        }

        Builder col(String n, String type, String d) {
            cols.add(new Column(n, type, d));
            return this;
        }

        Builder constraint(String c) {
            constraints.add(c);
            return this;
        }

        Builder index(String... columns) {
            indexes.add("CREATE INDEX idx_" + name + "_" + String.join("_", columns) + " ON " + name + "(" + String.join(",", columns) + ")");
            return this;
        }

        void done() {
            TABLES.put(name, new Table(name, doc, List.copyOf(cols), List.copyOf(constraints), List.copyOf(indexes)));
        }
    }

    public static Table get(String name) {
        Table t = TABLES.get(name);
        if (t == null) throw new IllegalArgumentException("unknown table " + name);
        return t;
    }

    static {
        table("meta", "Export metadata: timestamps, versions, which passes ran, counts.")
                .col("key", "TEXT PRIMARY KEY", "Metadata key.")
                .col("value", "TEXT", "Metadata value.").done();

        table("mods", "Every loaded mod.")
                .col("id", "TEXT PRIMARY KEY", "Mod id (namespace of its registry entries).")
                .col("name", "TEXT", "Display name.")
                .col("version", "TEXT", "Installed version.")
                .col("description", "TEXT", "Mod description from its metadata.").done();

        table("resources", "Every thing a recipe, loot table or JEI slot can hold: items, fluids, Mekanism chemicals and any other "
                + "JEI ingredient type. One row per (kind, id, components); item variants with data components "
                + "(potions, enchanted books, filled tanks) are separate rows with non-empty `components`.")
                .col("pk", "INTEGER PRIMARY KEY", "Row key used by every other table.")
                .col("kind", "TEXT NOT NULL", "item | fluid | chemical | <other JEI ingredient kind>.")
                .col("id", "TEXT NOT NULL", "Registry id, e.g. minecraft:iron_ingot.")
                .col("components", "TEXT NOT NULL DEFAULT ''", "Data component patch as JSON, '' for the plain item.")
                .col("mod", "TEXT", "Namespace of id.")
                .col("name", "TEXT", "Display name in the game's language at export time.")
                .col("translation_key", "TEXT", "Translation key of the name.")
                .col("rarity", "TEXT", "Item rarity: common | uncommon | rare | epic.")
                .col("max_stack", "INTEGER", "Max stack size.")
                .col("max_damage", "INTEGER", "Durability (0 = not damageable).")
                .col("food", "TEXT", "Food properties as 'nutrition/saturation', NULL if not food.")
                .col("block", "TEXT", "Block id this item places, or the block of a fluid.")
                .col("in_registry", "INTEGER", "1 if the id is registered (0 for ids only seen in data).")
                .col("jei_visible", "INTEGER", "1 if JEI lists it, 0 if hidden (e.g. removed by KubeJS), NULL if JEI pass did not run.")
                .constraint("UNIQUE(kind, id, components)")
                .index("id").index("mod").done();

        table("tags", "Resolved tags of every registry (after datapacks and KubeJS).")
                .col("registry", "TEXT NOT NULL", "Registry path, e.g. item, fluid, block, entity_type, worldgen/biome.")
                .col("tag", "TEXT NOT NULL", "Tag id without '#'.")
                .col("member", "TEXT NOT NULL", "Member id.")
                .index("registry", "tag").index("registry", "member").done();

        table("categories", "JEI recipe categories (client pass).")
                .col("uid", "TEXT PRIMARY KEY", "Category uid; also recipes.type for JEI recipes.")
                .col("title", "TEXT", "Category title.")
                .col("mod", "TEXT", "Namespace of uid.")
                .col("recipe_class", "TEXT", "Java class of the category's recipe objects.")
                .col("recipe_count", "INTEGER", "Recipes JEI has in this category.")
                .col("exported", "INTEGER", "Recipes exported (lower when capped or skipped).")
                .col("errors", "INTEGER", "Recipes that failed to lay out.").done();

        table("category_catalysts", "Machines/workstations of a JEI category (the block you need to run its recipes).")
                .col("category_uid", "TEXT NOT NULL", "categories.uid.")
                .col("idx", "INTEGER", "Order within the category.")
                .col("resource_pk", "INTEGER NOT NULL", "resources.pk of the catalyst.")
                .index("category_uid").index("resource_pk").done();

        table("recipes", "Recipes. source='server' rows come from the server recipe manager (after KubeJS); source='jei' rows "
                + "come from JEI categories and include non-datapack recipes (world interactions, JER drops, chemicals). "
                + "A JEI row with server_pk set describes the same recipe as that server row; analysis prefers the JEI row.")
                .col("pk", "INTEGER PRIMARY KEY", "Row key.")
                .col("id", "TEXT", "Recipe id (server id, or JEI registry name when it has one).")
                .col("source", "TEXT NOT NULL", "server | jei.")
                .col("type", "TEXT", "Server: recipe type id. JEI: category uid.")
                .col("serializer", "TEXT", "Server: recipe serializer id.")
                .col("mod", "TEXT", "Namespace of id (or of type when id is NULL).")
                .col("server_pk", "INTEGER", "JEI rows: recipes.pk of the server recipe with the same id.")
                .col("raw_json", "TEXT", "Server: full recipe JSON (encoded with the recipe codec).")
                .col("error", "TEXT", "Why encoding or slot extraction failed, if it did.")
                .index("id").index("type").index("server_pk").done();

        table("recipe_slots", "Slots of a recipe. All input slots are required (AND); the options of one slot are alternatives (OR). "
                + "A slot with `tag` set accepts every member of that tag (see tags) and has no slot_options rows.")
                .col("pk", "INTEGER PRIMARY KEY", "Row key.")
                .col("recipe_pk", "INTEGER NOT NULL", "recipes.pk.")
                .col("idx", "INTEGER", "Slot order.")
                .col("role", "TEXT NOT NULL", "input | output | catalyst | render_only.")
                .col("tag_kind", "TEXT", "Registry of tag: item | fluid | ...")
                .col("tag", "TEXT", "Tag id when the slot is a whole tag.")
                .col("amount", "REAL", "Count/amount for a tag slot (options carry their own).")
                .col("chance", "REAL", "Output chance 0..1 when known.")
                .col("confidence", "TEXT", "api (from recipe/JEI API) | json (inferred from recipe JSON).")
                .col("name", "TEXT", "JEI slot name, if any.")
                .index("recipe_pk").index("tag").done();

        table("slot_options", "Alternatives of a slot.")
                .col("slot_pk", "INTEGER NOT NULL", "recipe_slots.pk.")
                .col("resource_pk", "INTEGER NOT NULL", "resources.pk.")
                .col("amount", "REAL", "Item count / fluid mB / chemical amount.")
                .index("slot_pk").index("resource_pk").done();

        table("jei_info", "JEI information pages (text mods and KubeJS attach to items, often explaining how to get them).")
                .col("resource_pk", "INTEGER NOT NULL", "resources.pk.")
                .col("text", "TEXT", "Page text.")
                .index("resource_pk").done();

        table("creative_tabs", "Creative tab contents (client pass).")
                .col("tab", "TEXT NOT NULL", "Creative tab id.")
                .col("title", "TEXT", "Tab title.")
                .col("idx", "INTEGER", "Position in the tab.")
                .col("resource_pk", "INTEGER NOT NULL", "resources.pk.")
                .index("tab").index("resource_pk").done();

        table("loot_tables", "Every loot table (after datapacks).")
                .col("id", "TEXT PRIMARY KEY", "Loot table id.")
                .col("kind", "TEXT", "Parameter set: block | entity | chest | fishing | archaeology | gift | equipment | ...")
                .col("owner", "TEXT", "Block or entity id whose default loot table this is.")
                .col("raw_json", "TEXT", "Full loot table JSON.")
                .col("error", "TEXT", "Encoding error, if any.")
                .index("owner").done();

        table("loot_drops", "Flattened loot entries. probability is a rough per-opening chance to get the entry at least once "
                + "(weight share x random_chance conditions x rolls), ignoring other conditions, which are kept in `conditions`.")
                .col("table_id", "TEXT NOT NULL", "loot_tables.id.")
                .col("pool", "INTEGER", "Pool index.")
                .col("entry_kind", "TEXT", "item | tag | table (reference to another table) | other.")
                .col("resource_pk", "INTEGER", "resources.pk for item entries.")
                .col("tag", "TEXT", "Item tag for tag entries.")
                .col("ref_table", "TEXT", "Referenced loot table for table entries.")
                .col("probability", "REAL", "Approximate chance per opening/kill/break (NULL if unknown).")
                .col("min_count", "REAL", "Minimum count after set_count.")
                .col("max_count", "REAL", "Maximum count after set_count.")
                .col("conditions", "TEXT", "Pool and entry conditions as JSON (killed_by_player, match_tool, ...).")
                .index("table_id").index("resource_pk").index("ref_table").done();

        table("loot_modifiers", "NeoForge global loot modifiers (mods use them to add drops to existing tables).")
                .col("id", "TEXT PRIMARY KEY", "Modifier id.")
                .col("type", "TEXT", "Modifier serializer.")
                .col("raw_json", "TEXT", "Full modifier JSON (conditions name the tables it applies to).")
                .col("error", "TEXT", "Encoding error, if any.").done();

        table("loot_modifier_refs", "Registry ids mentioned in a loot modifier's JSON.")
                .col("modifier_id", "TEXT NOT NULL", "loot_modifiers.id.")
                .col("registry", "TEXT", "item | fluid | loot_table | ...")
                .col("ref_id", "TEXT", "Referenced id.")
                .col("is_tag", "INTEGER", "1 if ref_id is a tag.")
                .index("ref_id").done();

        table("advancements", "Every advancement (after datapacks).")
                .col("id", "TEXT PRIMARY KEY", "Advancement id (use in FTB Quests advancement tasks).")
                .col("parent", "TEXT", "Parent advancement id.")
                .col("mod", "TEXT", "Namespace.")
                .col("title", "TEXT", "Title in the game's language.")
                .col("description", "TEXT", "Description.")
                .col("frame", "TEXT", "task | goal | challenge; NULL for hidden recipe advancements without display.")
                .col("hidden", "INTEGER", "1 if hidden until earned.")
                .col("icon", "TEXT", "Icon item id.")
                .col("criteria_json", "TEXT", "Criteria JSON.")
                .col("requirements_json", "TEXT", "Requirements (OR-lists of criterion names that are ANDed).")
                .col("rewards_json", "TEXT", "Rewards JSON.")
                .index("parent").done();

        table("advancement_refs", "Registry ids mentioned by each advancement criterion (items to obtain, entities to kill, "
                + "dimensions, structures, biomes, effects, ...), validated against the registries.")
                .col("advancement_id", "TEXT NOT NULL", "advancements.id.")
                .col("criterion", "TEXT", "Criterion name.")
                .col("trigger", "TEXT", "Criterion trigger id.")
                .col("registry", "TEXT", "Registry of ref_id: item | entity_type | dimension | worldgen/structure | worldgen/biome | ...")
                .col("ref_id", "TEXT", "Referenced id.")
                .col("is_tag", "INTEGER", "1 if ref_id is a tag.")
                .index("advancement_id").index("ref_id").done();

        table("dimensions", "Dimensions present in the save.")
                .col("id", "TEXT PRIMARY KEY", "Dimension id.")
                .col("type", "TEXT", "Dimension type id.")
                .col("generator", "TEXT", "Chunk generator class.")
                .col("noise_settings", "TEXT", "Noise settings id for noise generators.").done();

        table("biomes", "Every registered biome.")
                .col("id", "TEXT PRIMARY KEY", "Biome id.")
                .col("mod", "TEXT", "Namespace.")
                .col("name", "TEXT", "Display name.").done();

        table("biome_dimensions", "Which biomes each dimension's biome source can place.")
                .col("biome", "TEXT NOT NULL", "Biome id.")
                .col("dimension", "TEXT NOT NULL", "Dimension id.")
                .index("biome").index("dimension").done();

        table("structures", "Every registered structure (use in FTB Quests structure tasks).")
                .col("id", "TEXT PRIMARY KEY", "Structure id.")
                .col("mod", "TEXT", "Namespace.")
                .col("type", "TEXT", "Structure type.")
                .col("step", "TEXT", "Generation step.").done();

        table("structure_biomes", "Biomes a structure can generate in.")
                .col("structure", "TEXT NOT NULL", "Structure id.")
                .col("biome", "TEXT NOT NULL", "Biome id.")
                .index("structure").index("biome").done();

        table("spawns", "Natural mob spawns: biome spawn lists and structure spawn overrides.")
                .col("context_kind", "TEXT", "biome | structure.")
                .col("context", "TEXT", "Biome or structure id.")
                .col("entity", "TEXT", "Entity type id.")
                .col("category", "TEXT", "Mob category.")
                .col("weight", "INTEGER", "Spawn weight.")
                .col("min_count", "INTEGER", "Group min.")
                .col("max_count", "INTEGER", "Group max.")
                .index("entity").index("context").done();

        table("worldgen_blocks", "Blocks placed by world generation: biome features (following nested feature references) and "
                + "noise/surface settings. Their drops count as raw resources in the analysis.")
                .col("block", "TEXT NOT NULL", "Block id.")
                .col("source_registry", "TEXT", "worldgen/configured_feature | worldgen/noise_settings | ...")
                .col("source_id", "TEXT", "Id of the feature or settings that places it.")
                .index("block").done();

        table("entities", "Every entity type.")
                .col("id", "TEXT PRIMARY KEY", "Entity type id.")
                .col("mod", "TEXT", "Namespace.")
                .col("name", "TEXT", "Display name.")
                .col("category", "TEXT", "Mob category (monster, creature, misc, ...).")
                .col("loot_table", "TEXT", "Default loot table id.")
                .col("is_boss", "INTEGER", "1 if in #c:bosses.")
                .col("natural_spawn", "INTEGER", "1 if it appears in any spawns row.").done();

        // ---- analysis ----
        table("resource_stats", "Analysis: progression tier of each resource. Tier 0 = obtainable without crafting (world "
                + "generation drops, mob drops, chest/fishing/archaeology loot, loot modifiers, JEI recipes without inputs, "
                + "config seeds). Tier of a recipe = 1 + max(tier of its cheapest option per input slot, cheapest catalyst). "
                + "Tier of a resource = min over its sources. NULL tier = unreachable from the seeds (creative-only, "
                + "or obtained in a way the export can't see).")
                .col("resource_pk", "INTEGER PRIMARY KEY", "resources.pk.")
                .col("tier", "INTEGER", "Progression depth; NULL if unreachable.")
                .col("source", "TEXT", "How the best tier is reached: 'recipe' or 'seed:<kind>:<id>'.")
                .col("best_recipe_pk", "INTEGER", "recipes.pk of the recipe giving the best tier (NULL for seeds).")
                .col("producers", "INTEGER", "Recipes (analysis set) that output it.")
                .col("consumers", "INTEGER", "Recipes (analysis set) that accept it in an input slot (directly or via tag).")
                .col("loot_probability", "REAL", "Best per-opening probability across loot tables (NULL if no loot source).")
                .col("loot_sources", "INTEGER", "Number of loot tables that can drop it.")
                .col("boss_drop", "INTEGER", "1 if a #c:bosses entity's loot drops it.")
                .index("tier").done();

        table("best_inputs", "Analysis: for each recipe that is some resource's best_recipe, the cheapest option chosen for "
                + "each input slot and the cheapest catalyst. Follow it recursively to get a crafting path (see v_best_edges).")
                .col("recipe_pk", "INTEGER NOT NULL", "recipes.pk.")
                .col("role", "TEXT", "input | catalyst.")
                .col("resource_pk", "INTEGER NOT NULL", "resources.pk of the chosen option.")
                .index("recipe_pk").done();

        table("mod_stats", "Analysis: tier distribution of each mod's items (for ordering chapters).")
                .col("mod", "TEXT PRIMARY KEY", "Mod id.")
                .col("items", "INTEGER", "Registered items.")
                .col("reachable", "INTEGER", "Items with a tier.")
                .col("min_tier", "INTEGER", "Lowest tier.")
                .col("median_tier", "INTEGER", "Median tier.")
                .col("max_tier", "INTEGER", "Highest tier.")
                .col("recipes", "INTEGER", "Analysis recipes outputting this mod's items.").done();

        table("_doc", "Documentation of every table, view and column in this database.")
                .col("object", "TEXT", "Table or view name.")
                .col("column", "TEXT", "Column name, '' for the object itself.")
                .col("text", "TEXT", "Description.").done();

        VIEWS.add(new View("v_items", "Items with names and analysis stats.", """
                SELECT r.pk, r.id, r.components, r.mod, r.name, r.rarity, r.jei_visible, s.tier, s.source, s.producers,
                       s.consumers, s.loot_probability, s.loot_sources, s.boss_drop
                FROM resources r LEFT JOIN resource_stats s ON s.resource_pk = r.pk WHERE r.kind = 'item'"""));
        VIEWS.add(new View("v_producers", "What makes each resource: one row per (output resource, recipe), with the "
                + "machine/category. Expands only explicit options, not tag outputs.", """
                SELECT r.pk AS resource_pk, r.id AS resource, rc.pk AS recipe_pk, rc.id AS recipe_id, rc.source, rc.type,
                       o.amount, s.chance
                FROM slot_options o JOIN recipe_slots s ON s.pk = o.slot_pk JOIN recipes rc ON rc.pk = s.recipe_pk
                JOIN resources r ON r.pk = o.resource_pk WHERE s.role = 'output'"""));
        VIEWS.add(new View("v_uses", "Where each resource is used as an input (explicit options and tag slots).", """
                SELECT r.pk AS resource_pk, r.id AS resource, rc.pk AS recipe_pk, rc.id AS recipe_id, rc.source, rc.type,
                       NULL AS via_tag
                FROM slot_options o JOIN recipe_slots s ON s.pk = o.slot_pk JOIN recipes rc ON rc.pk = s.recipe_pk
                JOIN resources r ON r.pk = o.resource_pk WHERE s.role = 'input'
                UNION ALL
                SELECT r.pk, r.id, rc.pk, rc.id, rc.source, rc.type, s.tag
                FROM recipe_slots s JOIN recipes rc ON rc.pk = s.recipe_pk
                JOIN tags t ON t.registry = s.tag_kind AND t.tag = s.tag
                JOIN resources r ON r.id = t.member AND r.kind = s.tag_kind AND r.components = ''
                WHERE s.role = 'input' AND s.tag IS NOT NULL"""));
        VIEWS.add(new View("v_best_edges", "Cheapest-path edges: output resource -> its best recipe -> chosen inputs.", """
                SELECT st.resource_pk AS output_pk, ro.id AS output, st.tier AS output_tier, rc.pk AS recipe_pk,
                       rc.id AS recipe_id, rc.type AS recipe_type, b.role, b.resource_pk AS input_pk, ri.id AS input,
                       si.tier AS input_tier
                FROM resource_stats st JOIN resources ro ON ro.pk = st.resource_pk
                JOIN recipes rc ON rc.pk = st.best_recipe_pk
                JOIN best_inputs b ON b.recipe_pk = rc.pk JOIN resources ri ON ri.pk = b.resource_pk
                LEFT JOIN resource_stats si ON si.resource_pk = b.resource_pk"""));
        VIEWS.add(new View("v_exotic", "Exotic-collection candidates that can actually be obtained: boss drops, items no "
                + "recipe makes but loot does (rarest first), and rare/epic items with a known source. `reason` says which.", """
                SELECT r.pk, r.id, r.name, r.mod, r.rarity, s.tier, s.producers, s.loot_probability, s.loot_sources, s.boss_drop,
                       CASE WHEN s.boss_drop = 1 THEN 'boss_drop'
                            WHEN s.producers = 0 AND s.loot_sources > 0 THEN 'loot_only'
                            ELSE 'rare_item' END AS reason
                FROM resources r JOIN resource_stats s ON s.resource_pk = r.pk
                WHERE r.kind = 'item' AND r.components = '' AND (
                      s.boss_drop = 1
                   OR (s.producers = 0 AND s.loot_sources > 0)
                   OR (r.rarity IN ('epic', 'rare') AND s.tier IS NOT NULL))
                ORDER BY s.boss_drop DESC, s.loot_probability IS NULL, s.loot_probability ASC"""));
        VIEWS.add(new View("v_unobtainable", "Registered, JEI-visible items with no source the export can see: creative-only "
                + "items, but also code-driven drops (e.g. the Wither's nether star), trades and structure-placed blocks. "
                + "Check these by hand before using them in quests; some are great exotic targets.", """
                SELECT r.pk, r.id, r.name, r.mod, r.rarity, s.consumers
                FROM resources r JOIN resource_stats s ON s.resource_pk = r.pk
                WHERE r.kind = 'item' AND r.components = '' AND r.in_registry = 1 AND s.tier IS NULL
                  AND COALESCE(r.jei_visible, 1) = 1
                ORDER BY r.mod, r.id"""));
        VIEWS.add(new View("v_adv_tree", "Advancement tree with depth and root.", """
                WITH RECURSIVE t(id, root, depth) AS (
                  SELECT id, id, 0 FROM advancements WHERE parent IS NULL
                  UNION ALL SELECT a.id, t.root, t.depth + 1 FROM advancements a JOIN t ON a.parent = t.id)
                SELECT t.id, t.root, t.depth, a.title, a.description, a.frame, a.hidden FROM t JOIN advancements a ON a.id = t.id"""));
    }

    private Schema() {}
}
