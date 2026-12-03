package dev.lasm.agentexporter.gametest;

import com.google.gson.JsonParser;
import dev.lasm.agentexporter.AgentExporter;
import dev.lasm.agentexporter.analysis.Analysis;
import dev.lasm.agentexporter.db.ExportDb;
import dev.lasm.agentexporter.export.ExportSession;
import dev.lasm.agentexporter.export.ServerPass;
import dev.lasm.agentexporter.export.json.LootJson;
import dev.lasm.agentexporter.export.json.RecipeJson;
import dev.lasm.agentexporter.export.json.RefWalker;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Runs the server export against the vanilla game-test server and checks the database. Run with
 * {@code ./gradlew runGameTestServer}; the database stays at run/agentexporter-test/export.sqlite for inspection.
 */
@GameTestHolder(AgentExporter.MODID)
@PrefixGameTestTemplate(false)
public class ExportTests {
    private static Path db;
    private static Throwable failure;

    private static synchronized Path export(MinecraftServer server) {
        if (db == null && failure == null) {
            try {
                Path out = FMLPaths.GAMEDIR.get().resolve("agentexporter-test").resolve("export.sqlite");
                ExportSession s = new ExportSession();
                ServerPass.run(server, s, true, msg -> AgentExporter.LOGGER.info("[test export] {}", msg));
                ExportDb.write(s, out, new Analysis.Options(Set.of("minecraft:fuel"), List.of()), msg -> {});
                db = out;
            } catch (Throwable t) {
                failure = t;
                AgentExporter.LOGGER.error("test export failed", t);
            }
        }
        if (failure != null) throw new IllegalStateException("export failed: " + failure, failure);
        return db;
    }

    private static Object query(GameTestHelper helper, String sql) {
        try (Connection c = ExportDb.open(export(helper.getLevel().getServer())); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getObject(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException(sql + ": " + e, e);
        }
    }

    private static long count(GameTestHelper helper, String sql) {
        Object o = query(helper, sql);
        return o == null ? 0 : ((Number) o).longValue();
    }

    @GameTest(template = "empty")
    public static void noStepErrors(GameTestHelper helper) {
        long errors = count(helper, "SELECT count(*) FROM meta WHERE key LIKE 'error_%'");
        helper.assertTrue(errors == 0, "export steps failed: " + query(helper, "SELECT group_concat(key || '=' || value, '; ') FROM meta WHERE key LIKE 'error_%'"));
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void everyItemIsAResource(GameTestHelper helper) {
        long items = count(helper, "SELECT count(*) FROM resources WHERE kind='item' AND in_registry=1");
        helper.assertTrue(items == BuiltInRegistries.ITEM.size(), "items " + items + " != registry " + BuiltInRegistries.ITEM.size());
        helper.assertTrue("Iron Ingot".equals(query(helper, "SELECT name FROM resources WHERE id='minecraft:iron_ingot' AND kind='item'")), "item names");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void smeltingRecipe(GameTestHelper helper) {
        long n = count(helper, """
                SELECT count(*) FROM recipes rc
                JOIN recipe_slots si ON si.recipe_pk = rc.pk AND si.role = 'input'
                JOIN slot_options oi ON oi.slot_pk = si.pk JOIN resources ri ON ri.pk = oi.resource_pk AND ri.id = 'minecraft:raw_iron'
                JOIN recipe_slots so ON so.recipe_pk = rc.pk AND so.role = 'output'
                JOIN slot_options oo ON oo.slot_pk = so.pk JOIN resources ro ON ro.pk = oo.resource_pk AND ro.id = 'minecraft:iron_ingot'
                WHERE rc.type = 'minecraft:smelting'""");
        helper.assertTrue(n > 0, "raw_iron -> iron_ingot smelting recipe missing");
        long tagSlots = count(helper, "SELECT count(*) FROM recipe_slots WHERE tag = 'minecraft:planks'");
        helper.assertTrue(tagSlots > 0, "tag slots missing");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void tiersFollowRecipes(GameTestHelper helper) {
        Object log = query(helper, "SELECT tier FROM v_items WHERE id='minecraft:oak_log' AND components=''");
        Object torch = query(helper, "SELECT tier FROM v_items WHERE id='minecraft:redstone_torch' AND components=''");
        Object comparator = query(helper, "SELECT tier FROM v_items WHERE id='minecraft:comparator' AND components=''");
        helper.assertTrue(log != null && ((Number) log).intValue() == 0, "oak_log should be tier 0, got " + log);
        helper.assertTrue(torch != null && comparator != null, "torch/comparator unreachable: " + torch + " " + comparator);
        helper.assertTrue(((Number) comparator).intValue() > ((Number) torch).intValue(), "comparator tier " + comparator + " <= torch tier " + torch);
        helper.assertTrue(count(helper, "SELECT count(*) FROM v_best_edges WHERE output = 'minecraft:comparator' AND input = 'minecraft:redstone_torch'") > 0,
                "comparator path should go through redstone_torch");
        // Invariant: a recipe-made resource sits exactly one tier above the deepest input chosen for its best recipe.
        long bad = count(helper, """
                SELECT count(*) FROM resource_stats st WHERE st.source = 'recipe' AND st.tier != 1 + (
                  SELECT max(si.tier) FROM best_inputs b JOIN resource_stats si ON si.resource_pk = b.resource_pk
                  WHERE b.recipe_pk = st.best_recipe_pk)""");
        helper.assertTrue(bad == 0, bad + " resources violate the tier invariant");
        // Loot-only seeds stay at tier 0 even if craftable later.
        helper.assertTrue(count(helper, "SELECT count(*) FROM resource_stats WHERE tier = 0 AND source NOT LIKE 'seed:%'") == 0, "tier 0 must be a seed");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void advancements(GameTestHelper helper) {
        helper.assertTrue("minecraft:story/iron_tools".equals(query(helper, "SELECT parent FROM advancements WHERE id='minecraft:story/mine_diamond'")),
                "mine_diamond parent");
        helper.assertTrue(count(helper, "SELECT count(*) FROM advancement_refs WHERE advancement_id='minecraft:story/mine_diamond' AND ref_id='minecraft:diamond'") > 0,
                "mine_diamond item ref");
        helper.assertTrue(count(helper, "SELECT count(*) FROM advancement_refs WHERE advancement_id='minecraft:story/enter_the_nether' AND registry='dimension' AND ref_id='minecraft:the_nether'") > 0,
                "enter_the_nether dimension ref");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void lootAndWorld(GameTestHelper helper) {
        helper.assertTrue(count(helper, """
                SELECT count(*) FROM loot_drops d JOIN loot_tables t ON t.id = d.table_id JOIN resources r ON r.pk = d.resource_pk
                WHERE t.owner = 'minecraft:zombie' AND r.id = 'minecraft:rotten_flesh'""") > 0, "zombie drops rotten_flesh");
        helper.assertTrue(count(helper, "SELECT count(*) FROM worldgen_blocks WHERE block='minecraft:diamond_ore'") > 0, "diamond ore generates");
        helper.assertTrue(count(helper, "SELECT count(*) FROM spawns WHERE entity='minecraft:zombie' AND context_kind='biome'") > 0, "zombie spawns");
        helper.assertTrue(count(helper, "SELECT count(*) FROM structure_biomes WHERE structure='minecraft:village_plains'") > 0, "village biomes");
        helper.assertTrue(count(helper, "SELECT count(*) FROM tags WHERE registry='item' AND tag='minecraft:planks' AND member='minecraft:oak_planks'") > 0, "planks tag");
        helper.assertTrue("loot_only".equals(query(helper, "SELECT reason FROM v_exotic WHERE id='minecraft:enchanted_golden_apple'")),
                "enchanted golden apple is a loot-only exotic");
        // The Wither drops its star from code, not its loot table: it must show up as having no visible source.
        helper.assertTrue(count(helper, "SELECT count(*) FROM v_unobtainable WHERE id='minecraft:nether_star'") == 1, "nether star unobtainable");
        helper.assertTrue(count(helper, "SELECT count(*) FROM v_exotic WHERE id='minecraft:command_block'") == 0, "command block not exotic");
        helper.succeed();
    }

    private static RefWalker vanillaWalker() {
        Predicate<ResourceLocation> item = BuiltInRegistries.ITEM::containsKey, fluid = BuiltInRegistries.FLUID::containsKey;
        return new RefWalker(Map.of("item", item, "fluid", fluid, "chemical", rl -> rl.getPath().equals("hydrogen")));
    }

    @GameTest(template = "empty")
    public static void recipeJsonHeuristics(GameTestHelper helper) {
        RecipeJson rj = new RecipeJson(vanillaWalker());
        List<RecipeJson.Slot> slots = rj.extract(JsonParser.parseString("""
                {"type": "mekanism:crushing", "input": {"count": 1, "tag": "c:ores/iron"},
                 "output": {"count": 2, "id": "minecraft:iron_ingot"},
                 "fluid_input": {"amount": 100, "fluid": "minecraft:water"},
                 "chemical_output": {"amount": 10, "id": "mekanism:hydrogen"},
                 "ingredients": [[{"item": "minecraft:coal"}, {"item": "minecraft:charcoal"}], {"item": "minecraft:stick"}]}"""));
        helper.assertTrue(slots.stream().anyMatch(s -> s.role().equals("input") && "c:ores/iron".equals(s.tag())), "tag input: " + slots);
        helper.assertTrue(slots.stream().anyMatch(s -> s.role().equals("output") && s.options().size() == 1
                && s.options().get(0).id().equals("minecraft:iron_ingot") && s.options().get(0).amount() == 2), "item output: " + slots);
        helper.assertTrue(slots.stream().anyMatch(s -> s.role().equals("input") && !s.options().isEmpty()
                && s.options().get(0).kind().equals("fluid")), "fluid input: " + slots);
        helper.assertTrue(slots.stream().anyMatch(s -> s.role().equals("output") && !s.options().isEmpty()
                && s.options().get(0).kind().equals("chemical")), "chemical output: " + slots);
        helper.assertTrue(slots.stream().anyMatch(s -> s.options().size() == 2), "OR group: " + slots);
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void lootProbabilities(GameTestHelper helper) {
        List<LootJson.Drop> drops = new LootJson(vanillaWalker()).drops(JsonParser.parseString("""
                {"type": "minecraft:chest", "pools": [{"rolls": 1, "entries": [
                  {"type": "minecraft:item", "name": "minecraft:diamond", "weight": 1,
                   "functions": [{"function": "minecraft:set_count", "count": {"type": "minecraft:uniform", "min": 1, "max": 3}}]},
                  {"type": "minecraft:item", "name": "minecraft:stick", "weight": 3,
                   "conditions": [{"condition": "minecraft:random_chance", "chance": 0.5}]}]}]}""").getAsJsonObject());
        LootJson.Drop diamond = drops.stream().filter(d -> d.id().equals("minecraft:diamond")).findFirst().orElseThrow();
        LootJson.Drop stick = drops.stream().filter(d -> d.id().equals("minecraft:stick")).findFirst().orElseThrow();
        helper.assertTrue(Math.abs(diamond.probability() - 0.25) < 1e-9, "diamond p " + diamond.probability());
        helper.assertTrue(Math.abs(stick.probability() - 0.375) < 1e-9, "stick p " + stick.probability());
        helper.assertTrue(diamond.min() == 1 && diamond.max() == 3, "diamond count " + diamond.min() + ".." + diamond.max());
        helper.succeed();
    }
}
