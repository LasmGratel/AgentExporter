package dev.lasm.agentexporter.export.json;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Walks arbitrary data JSON (advancement criteria, loot modifiers, worldgen features) and reports registry ids found
 * under well-known keys, validated against the actual registries so random strings don't show up as references.
 */
public final class RefWalker {
    public record Ref(String registry, String id, boolean tag, String key) {}

    /** JSON key -> registries the value may belong to, tried in order. */
    private static final Map<String, List<String>> KEY_HINTS = Map.ofEntries(
            Map.entry("item", List.of("item")),
            Map.entry("items", List.of("item")),
            Map.entry("id", List.of("item", "fluid", "chemical")),
            Map.entry("fluid", List.of("fluid")),
            Map.entry("fluids", List.of("fluid")),
            Map.entry("chemical", List.of("chemical")),
            Map.entry("gas", List.of("chemical")),
            Map.entry("infuse_type", List.of("chemical")),
            Map.entry("block", List.of("block")),
            Map.entry("blocks", List.of("block")),
            Map.entry("Name", List.of("block")),
            Map.entry("entity", List.of("entity_type")),
            Map.entry("entity_type", List.of("entity_type")),
            Map.entry("type", List.of("entity_type")),
            Map.entry("dimension", List.of("dimension")),
            Map.entry("from", List.of("dimension")),
            Map.entry("to", List.of("dimension")),
            Map.entry("structure", List.of("worldgen/structure")),
            Map.entry("structures", List.of("worldgen/structure")),
            Map.entry("biome", List.of("worldgen/biome")),
            Map.entry("biomes", List.of("worldgen/biome")),
            Map.entry("effects", List.of("mob_effect")),
            Map.entry("effect", List.of("mob_effect")),
            Map.entry("potion", List.of("potion")),
            Map.entry("enchantment", List.of("enchantment")),
            Map.entry("enchantments", List.of("enchantment")),
            Map.entry("recipe", List.of("recipe")),
            Map.entry("recipes", List.of("recipe")),
            Map.entry("recipe_id", List.of("recipe")),
            Map.entry("loot_table", List.of("loot_table")),
            Map.entry("loot_table_id", List.of("loot_table")),
            Map.entry("feature", List.of("worldgen/placed_feature", "worldgen/configured_feature")),
            Map.entry("features", List.of("worldgen/placed_feature", "worldgen/configured_feature")),
            Map.entry("tag", List.of("item")));

    /** Keys whose value is an object keyed by ids (e.g. "effects": {"minecraft:speed": {...}}). */
    private static final Map<String, String> MAP_KEYS = Map.of("effects", "mob_effect", "enchantments", "enchantment");

    private final Map<String, Predicate<ResourceLocation>> registries;

    /** @param registries registry name (item, fluid, worldgen/biome, ...) -> membership test */
    public RefWalker(Map<String, Predicate<ResourceLocation>> registries) {
        this.registries = registries;
    }

    public boolean contains(String registry, String id) {
        Predicate<ResourceLocation> p = registries.get(registry);
        ResourceLocation rl = ResourceLocation.tryParse(id);
        return p != null && rl != null && p.test(rl);
    }

    public void walk(JsonElement e, Consumer<Ref> out) {
        walk(e, null, new ArrayDeque<>(), out);
    }

    private void walk(JsonElement e, String key, Deque<String> path, Consumer<Ref> out) {
        if (e == null || e.isJsonNull()) return;
        if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            String mapRegistry = key == null ? null : MAP_KEYS.get(key);
            for (Map.Entry<String, JsonElement> en : o.entrySet()) {
                if (mapRegistry != null) classify(en.getKey(), List.of(mapRegistry), key, out);
                String k = en.getKey();
                JsonElement v = en.getValue();
                List<String> hints = KEY_HINTS.get(k);
                if (hints != null) {
                    if (k.equals("tag")) hints = tagHints(o);
                    if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) classify(v.getAsString(), hints, k, out);
                    else if (v.isJsonArray()) for (JsonElement x : v.getAsJsonArray())
                        if (x.isJsonPrimitive() && x.getAsJsonPrimitive().isString()) classify(x.getAsString(), hints, k, out);
                }
                path.push(k);
                walk(v, k, path, out);
                path.pop();
            }
        } else if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            for (JsonElement x : a) walk(x, key, path, out);
        }
    }

    private static List<String> tagHints(JsonObject o) {
        return o.has("amount") && !o.has("count") ? List.of("fluid", "chemical") : List.of("item");
    }

    private void classify(String value, List<String> hints, String key, Consumer<Ref> out) {
        if (value.startsWith("#")) {
            String tag = value.substring(1);
            if (ResourceLocation.tryParse(tag) != null && !hints.isEmpty()) out.accept(new Ref(hints.get(0), tag, true, key));
            return;
        }
        ResourceLocation rl = ResourceLocation.tryParse(value);
        if (rl == null) return;
        for (String r : hints) {
            Predicate<ResourceLocation> p = registries.get(r);
            if (p != null && p.test(rl)) {
                out.accept(new Ref(r, rl.toString(), false, key));
                return;
            }
        }
    }
}
