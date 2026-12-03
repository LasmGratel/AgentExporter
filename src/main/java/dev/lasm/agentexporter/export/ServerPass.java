package dev.lasm.agentexporter.export;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import dev.lasm.agentexporter.AgentExporter;
import dev.lasm.agentexporter.export.json.LootJson;
import dev.lasm.agentexporter.export.json.RecipeJson;
import dev.lasm.agentexporter.export.json.RefWalker;
import dev.lasm.agentexporter.mixin.LootModifierManagerAccessor;
import dev.lasm.agentexporter.mixin.NeoForgeEventHandlerAccessor;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.locale.Language;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.loot.LootTable;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.Tags;
import net.neoforged.neoforge.common.loot.IGlobalLootModifier;
import net.neoforged.neoforgespi.language.IModInfo;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Everything readable on the logical server: recipes, loot, advancements, tags, worldgen, entities, items. */
public final class ServerPass {
    private final MinecraftServer server;
    private final ExportSession s;
    private final RegistryAccess regs;
    private final RegistryOps<JsonElement> ops;
    private final boolean raw;
    private final Consumer<String> progress;
    private RefWalker walker;

    private ServerPass(MinecraftServer server, ExportSession s, boolean raw, Consumer<String> progress) {
        this.server = server;
        this.s = s;
        this.regs = server.registryAccess();
        this.ops = RegistryOps.create(JsonOps.INSTANCE, regs);
        this.raw = raw;
        this.progress = progress;
    }

    public static void run(MinecraftServer server, ExportSession s, boolean raw, Consumer<String> progress) {
        new ServerPass(server, s, raw, progress).run();
    }

    private void run() {
        long t0 = System.currentTimeMillis();
        walker = new RefWalker(registryIndex());
        s.meta("minecraft_version", SharedConstants.getCurrentVersion().getName());
        s.meta("server_pass", "yes");
        step("mods", this::mods);
        step("items and fluids", this::resources);
        step("tags", this::tags);
        step("recipes", this::recipes);
        step("loot tables", this::loot);
        step("loot modifiers", this::lootModifiers);
        step("advancements", this::advancements);
        step("worldgen", this::worldgen);
        step("entities", this::entities);
        s.meta("server_pass_ms", System.currentTimeMillis() - t0);
    }

    private void step(String name, Runnable r) {
        progress.accept("server: " + name);
        try {
            r.run();
        } catch (Throwable t) {
            AgentExporter.LOGGER.error("Export step '{}' failed", name, t);
            s.meta("error_" + name.replace(' ', '_'), t.toString());
        }
    }

    // ---- helpers ----

    static String registryName(ResourceKey<? extends Registry<?>> key) {
        return key.location().getPath();
    }

    private Map<String, Predicate<ResourceLocation>> registryIndex() {
        Map<String, Predicate<ResourceLocation>> m = new HashMap<>();
        regs.registries().forEach(e -> {
            Registry<?> r = e.value();
            m.putIfAbsent(registryName(e.key()), r::containsKey);
        });
        Set<ResourceLocation> dims = new HashSet<>();
        for (ResourceKey<?> k : server.levelKeys()) dims.add(k.location());
        m.put("dimension", dims::contains);
        Set<ResourceLocation> loot = new HashSet<>(server.reloadableRegistries().getKeys(Registries.LOOT_TABLE));
        m.put("loot_table", loot::contains);
        m.put("recipe", rl -> server.getRecipeManager().byKey(rl).isPresent());
        return m;
    }

    private String json(DataResult<JsonElement> r, String[] error) {
        var res = r.result();
        if (res.isPresent()) return res.get().toString();
        error[0] = r.error().map(Object::toString).orElse("encode failed");
        return null;
    }

    private static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    // ---- passes ----

    private void mods() {
        for (IModInfo m : ModList.get().getMods())
            s.add("mods", m.getModId(), m.getDisplayName(), m.getVersion().toString(), m.getDescription().strip());
        s.meta("mod_count", ModList.get().getMods().size());
    }

    private void resources() {
        for (Item item : BuiltInRegistries.ITEM) {
            String id = BuiltInRegistries.ITEM.getKey(item).toString();
            try {
                ItemStack st = item.getDefaultInstance();
                s.resource("item", id);
                attr("item", id, "name", st.getHoverName().getString());
                attr("item", id, "translation_key", item.getDescriptionId());
                attr("item", id, "rarity", lower(st.getRarity()));
                attr("item", id, "max_stack", st.getMaxStackSize());
                attr("item", id, "max_damage", st.getMaxDamage());
                FoodProperties food = st.get(DataComponents.FOOD);
                if (food != null) attr("item", id, "food", food.nutrition() + "/" + food.saturation());
                if (item instanceof BlockItem bi) attr("item", id, "block", BuiltInRegistries.BLOCK.getKey(bi.getBlock()).toString());
            } catch (Throwable t) {
                AgentExporter.LOGGER.warn("item {}: {}", id, t.toString());
            }
            attr("item", id, "in_registry", 1);
        }
        for (Fluid f : BuiltInRegistries.FLUID) {
            if (f == Fluids.EMPTY) continue;
            String id = BuiltInRegistries.FLUID.getKey(f).toString();
            s.resource("fluid", id);
            attr("fluid", id, "in_registry", 1);
            try {
                attr("fluid", id, "name", f.getFluidType().getDescription().getString());
                attr("fluid", id, "translation_key", f.getFluidType().getDescriptionId());
                Block b = f.defaultFluidState().createLegacyBlock().getBlock();
                if (b != Blocks.AIR) attr("fluid", id, "block", BuiltInRegistries.BLOCK.getKey(b).toString());
            } catch (Throwable t) {
                AgentExporter.LOGGER.warn("fluid {}: {}", id, t.toString());
            }
        }
        // Mekanism chemicals and any other registry named "chemical".
        regs.registries().filter(e -> registryName(e.key()).equals("chemical")).forEach(e -> {
            for (ResourceLocation rl : e.value().keySet()) {
                s.resource("chemical", rl.toString());
                attr("chemical", rl.toString(), "in_registry", 1);
            }
        });
    }

    private void attr(String kind, String id, String col, Object v) {
        s.resourceAttr(kind, id, "", col, v, false);
    }

    private void tags() {
        regs.registries().forEach(e -> tagsOf(registryName(e.key()), e.value()));
    }

    private <T> void tagsOf(String name, Registry<T> reg) {
        reg.getTags().forEach(pair -> {
            String tag = pair.getFirst().location().toString();
            for (Holder<T> h : pair.getSecond())
                h.unwrapKey().ifPresent(k -> s.add("tags", name, tag, k.location().toString()));
        });
    }

    private void recipes() {
        RecipeJson fallback = new RecipeJson(walker);
        int n = 0;
        for (RecipeHolder<?> h : server.getRecipeManager().getRecipes()) {
            Recipe<?> recipe = h.value();
            String id = h.id().toString();
            String type = String.valueOf(BuiltInRegistries.RECIPE_TYPE.getKey(recipe.getType()));
            String serializer = String.valueOf(BuiltInRegistries.RECIPE_SERIALIZER.getKey(recipe.getSerializer()));
            String[] err = {null};
            String rawJson = null;
            JsonElement tree = null;
            try {
                DataResult<JsonElement> enc = Recipe.CODEC.encodeStart(ops, recipe);
                tree = enc.result().orElse(null);
                rawJson = json(enc, err);
            } catch (Throwable t) {
                err[0] = "encode: " + t;
            }
            int pk = s.recipe(id, "server", type, serializer, null, raw ? rawJson : null, err[0]);
            int idx = 0;
            boolean hasIn = false, hasOut = false;
            try {
                for (Ingredient ing : recipe.getIngredients()) {
                    if (ing.isEmpty()) {
                        idx++;
                        continue;
                    }
                    ingredientSlot(pk, idx++, "input", ing);
                    hasIn = true;
                }
            } catch (Throwable t) {
                err[0] = "ingredients: " + t;
            }
            try {
                ItemStack out = recipe.getResultItem(regs);
                if (out != null && !out.isEmpty()) {
                    int slot = s.slot(pk, idx++, "output", null, null, null, null, "api", null);
                    s.option(slot, Stacks.item(s, out, ops), (double) out.getCount());
                    hasOut = true;
                }
            } catch (Throwable t) {
                err[0] = "result: " + t;
            }
            if ((!hasIn || !hasOut) && tree != null) {
                for (RecipeJson.Slot js : fallback.extract(tree)) {
                    boolean in = js.role().equals("input");
                    if (in ? hasIn : hasOut) continue;
                    int slot = s.slot(pk, idx++, js.role(), js.tagKind(), js.tag(), js.amount(), js.chance(), "json", null);
                    for (RecipeJson.Option o : js.options()) s.option(slot, s.resource(o.kind(), o.id()), o.amount());
                }
            }
            n++;
        }
        s.meta("server_recipes", n);
    }

    private void ingredientSlot(int recipePk, int idx, String role, Ingredient ing) {
        if (!ing.isCustom()) {
            Ingredient.Value[] values = ing.getValues();
            if (values.length == 1 && values[0] instanceof Ingredient.TagValue tv) {
                s.slot(recipePk, idx, role, "item", tv.tag().location().toString(), 1.0, null, "api", null);
                return;
            }
        }
        int slot = s.slot(recipePk, idx, role, null, null, null, null, "api", null);
        Set<Integer> seen = new HashSet<>();
        for (ItemStack st : ing.getItems()) {
            int r = Stacks.item(s, st, ops);
            if (seen.add(r)) s.option(slot, r, (double) st.getCount());
        }
    }

    private void loot() {
        Map<String, String> owners = new HashMap<>();
        for (Block b : BuiltInRegistries.BLOCK)
            owners.putIfAbsent(b.getLootTable().location().toString(), BuiltInRegistries.BLOCK.getKey(b).toString());
        for (EntityType<?> t : BuiltInRegistries.ENTITY_TYPE)
            owners.putIfAbsent(t.getDefaultLootTable().location().toString(), BuiltInRegistries.ENTITY_TYPE.getKey(t).toString());
        LootJson parser = new LootJson(walker);
        ReloadableServerRegistries.Holder holder = server.reloadableRegistries();
        int n = 0;
        for (ResourceLocation id : holder.getKeys(Registries.LOOT_TABLE)) {
            String[] err = {null};
            String kind = null;
            String rawJson = null;
            try {
                LootTable table = holder.getLootTable(ResourceKey.create(Registries.LOOT_TABLE, id));
                DataResult<JsonElement> enc = LootTable.DIRECT_CODEC.encodeStart(ops, table);
                JsonElement tree = enc.result().orElse(null);
                rawJson = json(enc, err);
                if (tree != null && tree.isJsonObject()) {
                    JsonObject o = tree.getAsJsonObject();
                    kind = o.has("type") ? o.get("type").getAsString().replace("minecraft:", "") : null;
                    for (LootJson.Drop d : parser.drops(o)) {
                        Integer res = d.kind().equals("item") ? s.resource("item", d.id()) : null;
                        s.add("loot_drops", id.toString(), d.pool(), d.kind(), res,
                                d.kind().equals("tag") ? d.id() : null, d.kind().equals("table") ? d.id() : null,
                                d.probability(), d.min(), d.max(), d.conditions());
                    }
                }
            } catch (Throwable t) {
                err[0] = t.toString();
            }
            s.add("loot_tables", id.toString(), kind, owners.get(id.toString()), raw ? rawJson : null, err[0]);
            n++;
        }
        s.meta("loot_tables", n);
    }

    private void lootModifiers() {
        Map<ResourceLocation, IGlobalLootModifier> mods =
                ((LootModifierManagerAccessor) NeoForgeEventHandlerAccessor.agentexporter$getLootModifierManager()).agentexporter$getModifiers();
        for (var e : mods.entrySet()) {
            String id = e.getKey().toString();
            String[] err = {null};
            String rawJson = null, type = null;
            try {
                DataResult<JsonElement> enc = IGlobalLootModifier.DIRECT_CODEC.encodeStart(ops, e.getValue());
                JsonElement tree = enc.result().orElse(null);
                rawJson = json(enc, err);
                if (tree != null && tree.isJsonObject() && tree.getAsJsonObject().has("type"))
                    type = tree.getAsJsonObject().get("type").getAsString();
                if (tree != null) walker.walk(tree, ref -> s.add("loot_modifier_refs", id, ref.registry(), ref.id(), ref.tag() ? 1 : 0));
            } catch (Throwable t) {
                err[0] = t.toString();
            }
            s.add("loot_modifiers", id, type, rawJson, err[0]);
        }
    }

    private void advancements() {
        for (AdvancementHolder h : server.getAdvancements().getAllAdvancements()) {
            Advancement a = h.value();
            String id = h.id().toString();
            String title = null, desc = null, frame = null, icon = null;
            Integer hidden = null;
            if (a.display().isPresent()) {
                DisplayInfo d = a.display().get();
                title = d.getTitle().getString();
                desc = d.getDescription().getString();
                frame = d.getType().getSerializedName();
                hidden = d.isHidden() ? 1 : 0;
                icon = Stacks.itemId(d.getIcon());
            }
            String criteria = null, requirements = null, rewards = null;
            try {
                JsonElement tree = Advancement.CODEC.encodeStart(ops, a).result().orElse(null);
                if (tree != null && tree.isJsonObject()) {
                    JsonObject o = tree.getAsJsonObject();
                    criteria = o.has("criteria") ? o.get("criteria").toString() : null;
                    requirements = o.has("requirements") ? o.get("requirements").toString() : null;
                    rewards = o.has("rewards") ? o.get("rewards").toString() : null;
                    if (o.has("criteria")) for (var c : o.getAsJsonObject("criteria").entrySet()) {
                        JsonObject crit = c.getValue().getAsJsonObject();
                        String trigger = crit.has("trigger") ? crit.get("trigger").getAsString() : null;
                        Set<String> dedupe = new HashSet<>();
                        walker.walk(crit.get("conditions"), ref -> {
                            if (dedupe.add(ref.registry() + ref.id() + ref.tag()))
                                s.add("advancement_refs", id, c.getKey(), trigger, ref.registry(), ref.id(), ref.tag() ? 1 : 0);
                        });
                    }
                }
            } catch (Throwable t) {
                AgentExporter.LOGGER.warn("advancement {}: {}", id, t.toString());
            }
            s.add("advancements", id, a.parent().map(ResourceLocation::toString).orElse(null), h.id().getNamespace(),
                    title, desc, frame, hidden, icon, criteria, requirements, rewards);
        }
    }

    private void worldgen() {
        // Dimensions and the biomes their sources can place.
        for (ServerLevel level : server.getAllLevels()) {
            String dim = level.dimension().location().toString();
            ChunkGenerator gen = level.getChunkSource().getGenerator();
            String noise = gen instanceof NoiseBasedChunkGenerator ng
                    ? ng.generatorSettings().unwrapKey().map(k -> k.location().toString()).orElse("inline") : null;
            s.add("dimensions", dim, level.dimensionTypeRegistration().unwrapKey().map(k -> k.location().toString()).orElse(null),
                    gen.getClass().getName(), noise);
            for (Holder<Biome> b : gen.getBiomeSource().possibleBiomes())
                b.unwrapKey().ifPresent(k -> s.add("biome_dimensions", k.location().toString(), dim));
        }
        // Biomes, their spawns and the features they place.
        Registry<Biome> biomes = regs.registryOrThrow(Registries.BIOME);
        Registry<PlacedFeature> placed = regs.registryOrThrow(Registries.PLACED_FEATURE);
        Registry<ConfiguredFeature<?, ?>> configured = regs.registryOrThrow(Registries.CONFIGURED_FEATURE);
        ArrayDeque<Holder<?>> queue = new ArrayDeque<>();
        for (var e : biomes.entrySet()) {
            String id = e.getKey().location().toString();
            Biome biome = e.getValue();
            String key = "biome." + e.getKey().location().getNamespace() + "." + e.getKey().location().getPath();
            s.add("biomes", id, e.getKey().location().getNamespace(), Language.getInstance().getOrDefault(key, id));
            for (MobCategory cat : MobCategory.values())
                for (MobSpawnSettings.SpawnerData sd : biome.getMobSettings().getMobs(cat).unwrap())
                    s.add("spawns", "biome", id, BuiltInRegistries.ENTITY_TYPE.getKey(sd.type).toString(), cat.getName(),
                            sd.getWeight().asInt(), sd.minCount, sd.maxCount);
            for (HolderSet<PlacedFeature> set : biome.getGenerationSettings().features()) for (Holder<PlacedFeature> h : set) queue.add(h);
        }
        Set<String> visited = new HashSet<>();
        Set<String> blockRows = new HashSet<>();
        while (!queue.isEmpty()) {
            Holder<?> h = queue.poll();
            Object v = h.value();
            ConfiguredFeature<?, ?> cf;
            String cfId;
            if (v instanceof PlacedFeature pf) {
                String pid = h.unwrapKey().map(k -> k.location().toString()).orElse(null);
                if (pid != null && !visited.add("p" + pid)) continue;
                cf = pf.feature().value();
                cfId = pf.feature().unwrapKey().map(k -> k.location().toString()).orElse(pid == null ? "inline" : pid);
            } else if (v instanceof ConfiguredFeature<?, ?> c) {
                cf = c;
                cfId = h.unwrapKey().map(k -> k.location().toString()).orElse("inline");
            } else continue;
            if (!cfId.equals("inline") && !visited.add("c" + cfId)) continue;
            JsonElement tree;
            try {
                tree = ConfiguredFeature.DIRECT_CODEC.encodeStart(ops, cf).result().orElse(null);
            } catch (Throwable t) {
                continue;
            }
            if (tree == null) continue;
            walker.walk(tree, ref -> {
                if (ref.registry().equals("block") && !ref.tag() && blockRows.add(ref.id() + "|" + cfId))
                    s.add("worldgen_blocks", ref.id(), "worldgen/configured_feature", cfId);
            });
            followFeatureRefs(tree, placed, configured, queue);
        }
        for (var e : regs.registryOrThrow(Registries.NOISE_SETTINGS).entrySet()) {
            String id = e.getKey().location().toString();
            JsonElement tree = NoiseGeneratorSettings.DIRECT_CODEC.encodeStart(ops, e.getValue()).result().orElse(null);
            if (tree != null) walker.walk(tree, ref -> {
                if (ref.registry().equals("block") && !ref.tag() && blockRows.add(ref.id() + "|" + id))
                    s.add("worldgen_blocks", ref.id(), "worldgen/noise_settings", id);
            });
        }
        // Structures.
        for (var e : regs.registryOrThrow(Registries.STRUCTURE).entrySet()) {
            String id = e.getKey().location().toString();
            Structure st = e.getValue();
            s.add("structures", id, e.getKey().location().getNamespace(),
                    String.valueOf(BuiltInRegistries.STRUCTURE_TYPE.getKey(st.type())), st.step().getSerializedName());
            for (Holder<Biome> b : st.biomes()) b.unwrapKey().ifPresent(k -> s.add("structure_biomes", id, k.location().toString()));
            st.spawnOverrides().forEach((cat, ov) -> {
                for (MobSpawnSettings.SpawnerData sd : ov.spawns().unwrap())
                    s.add("spawns", "structure", id, BuiltInRegistries.ENTITY_TYPE.getKey(sd.type).toString(), cat.getName(),
                            sd.getWeight().asInt(), sd.minCount, sd.maxCount);
            });
        }
    }

    /** Nested features are encoded as registry ids: queue every string that names a placed or configured feature. */
    private static void followFeatureRefs(JsonElement e, Registry<PlacedFeature> placed, Registry<ConfiguredFeature<?, ?>> configured,
                                          ArrayDeque<Holder<?>> queue) {
        if (e == null) return;
        if (e.isJsonObject()) for (var en : e.getAsJsonObject().entrySet()) followFeatureRefs(en.getValue(), placed, configured, queue);
        else if (e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) followFeatureRefs(x, placed, configured, queue);
        else if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
            ResourceLocation rl = ResourceLocation.tryParse(e.getAsString());
            if (rl == null) return;
            placed.getHolder(rl).ifPresentOrElse(queue::add, () -> configured.getHolder(rl).ifPresent(queue::add));
        }
    }

    private void entities() {
        Set<String> natural = new HashSet<>();
        List<Object[]> spawns = s.rows().getOrDefault("spawns", List.of());
        for (Object[] row : spawns) natural.add((String) row[2]);
        for (EntityType<?> t : BuiltInRegistries.ENTITY_TYPE) {
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(t).toString();
            String name;
            try {
                name = t.getDescription().getString();
            } catch (Throwable x) {
                name = null;
            }
            s.add("entities", id, BuiltInRegistries.ENTITY_TYPE.getKey(t).getNamespace(), name, t.getCategory().getName(),
                    t.getDefaultLootTable().location().toString(), t.is(Tags.EntityTypes.BOSSES) ? 1 : 0, natural.contains(id) ? 1 : 0);
        }
    }
}
