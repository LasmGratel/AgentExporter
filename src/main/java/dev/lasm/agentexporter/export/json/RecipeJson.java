package dev.lasm.agentexporter.export.json;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Heuristic recipe I/O extraction from a recipe's JSON, for recipe classes whose {@code getIngredients()} /
 * {@code getResultItem()} return nothing (common for modded machines with fluid/chemical or multiple outputs).
 */
public final class RecipeJson {
    public record Option(String kind, String id, double amount) {}

    /** A slot: either a tag (tagKind/tag set, options empty) or a list of alternative options. */
    public record Slot(String role, String tagKind, String tag, List<Option> options, Double amount, Double chance) {}

    private static final Set<String> SKIP = Set.of("type", "group", "category", "conditions", "neoforge:conditions",
            "show_notification", "pattern", "fabric:load_conditions", "experience", "cookingtime", "processing_time",
            "duration", "energy", "time");
    private static final List<String> STACK_KEYS = List.of("item", "id", "fluid", "chemical", "gas", "infuse_type",
            "pigment", "slurry", "tag", "fluid_tag");

    private final RefWalker registries;

    public RecipeJson(RefWalker registries) {
        this.registries = registries;
    }

    public List<Slot> extract(JsonElement recipe) {
        List<Slot> out = new ArrayList<>();
        walk(recipe, "input", null, out);
        return out;
    }

    private void walk(JsonElement e, String role, String key, List<Slot> out) {
        if (e == null || e.isJsonNull()) return;
        if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            Slot s = stackSlot(o, role);
            if (s != null) {
                out.add(s);
                return;
            }
            for (var en : o.entrySet()) {
                if (SKIP.contains(en.getKey())) continue;
                walk(en.getValue(), roleOf(en.getKey(), role), en.getKey(), out);
            }
        } else if (e.isJsonArray()) {
            JsonArray a = e.getAsJsonArray();
            if (a.isEmpty()) return;
            // A singular key ("ingredient", "input") holding a list of stacks means alternatives.
            if (key != null && !key.endsWith("s") && allStacks(a)) {
                List<Option> opts = new ArrayList<>();
                for (JsonElement x : a) {
                    Slot s = stackSlot(x.getAsJsonObject(), role);
                    if (s != null) opts.addAll(s.options());
                }
                if (!opts.isEmpty()) out.add(new Slot(role, null, null, opts, null, null));
                return;
            }
            for (JsonElement x : a) {
                if (x.isJsonArray() && allStacks(x.getAsJsonArray())) {
                    List<Option> opts = new ArrayList<>();
                    for (JsonElement y : x.getAsJsonArray()) {
                        Slot s = stackSlot(y.getAsJsonObject(), role);
                        if (s != null) opts.addAll(s.options());
                    }
                    if (!opts.isEmpty()) out.add(new Slot(role, null, null, opts, null, null));
                } else {
                    walk(x, role, key, out);
                }
            }
        } else if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() && key != null && !SKIP.contains(key)) {
            // Old-style "result": "minecraft:stone".
            String v = e.getAsString();
            for (String kind : List.of("item", "fluid", "chemical")) {
                if (registries.contains(kind, v)) {
                    out.add(new Slot(role, null, null, List.of(new Option(kind, v, 1)), null, null));
                    return;
                }
            }
        }
    }

    private boolean allStacks(JsonArray a) {
        for (JsonElement x : a) if (!x.isJsonObject() || stackSlot(x.getAsJsonObject(), "input") == null) return false;
        return true;
    }

    private Slot stackSlot(JsonObject o, String role) {
        boolean fluidish = o.has("amount") && !o.has("count");
        for (String k : STACK_KEYS) {
            JsonElement v = o.get(k);
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) continue;
            String id = v.getAsString();
            double amount = number(o, "count", number(o, "amount", 1));
            Double chance = o.has("chance") ? (Double) number(o, "chance", 1) : o.has("probability") ? (Double) number(o, "probability", 1) : null;
            if (k.equals("tag") || k.equals("fluid_tag")) {
                String kind = k.equals("fluid_tag") || fluidish ? "fluid" : "item";
                return new Slot(role, kind, id.startsWith("#") ? id.substring(1) : id, List.of(), amount, chance);
            }
            List<String> kinds = switch (k) {
                case "fluid" -> List.of("fluid");
                case "chemical", "gas", "infuse_type", "pigment", "slurry" -> List.of("chemical");
                default -> fluidish ? List.of("fluid", "chemical", "item") : List.of("item", "fluid", "chemical");
            };
            for (String kind : kinds) {
                if (registries.contains(kind, id))
                    return new Slot(role, null, null, List.of(new Option(kind, id, amount)), null, chance);
            }
        }
        return null;
    }

    private static double number(JsonObject o, String key, double def) {
        JsonElement v = o.get(key);
        if (v instanceof JsonPrimitive p && p.isNumber()) return p.getAsDouble();
        return def;
    }

    static String roleOf(String key, String inherited) {
        String k = key.toLowerCase(Locale.ROOT);
        if (k.contains("result") || k.contains("output") || k.contains("product") || k.contains("secondary")
                || k.contains("byproduct") || k.equals("main") || k.contains("drops")) return "output";
        if (k.contains("input") || k.contains("ingredient") || k.contains("catalyst") || k.equals("base")
                || k.equals("addition") || k.equals("template") || k.contains("reagent") || k.equals("key")) return "input";
        return inherited;
    }
}
