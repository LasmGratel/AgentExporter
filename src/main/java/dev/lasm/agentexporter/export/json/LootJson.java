package dev.lasm.agentexporter.export.json;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;

/**
 * Flattens an encoded loot table into drop rows with a rough probability. Vanilla entry types are understood;
 * unknown modded entry types fall back to the {@link RefWalker} and keep the entry's weight share.
 */
public final class LootJson {
    /** kind: item | tag | table | other. */
    public record Drop(int pool, String kind, String id, Double probability, Double min, Double max, String conditions) {}

    private record Leaf(String kind, String id, double weight, double chance, double min, double max, JsonArray conditions,
                        boolean known) {}

    private final RefWalker walker;

    public LootJson(RefWalker walker) {
        this.walker = walker;
    }

    public List<Drop> drops(JsonObject table) {
        List<Drop> out = new ArrayList<>();
        double[] tableCount = countOf(table.getAsJsonArray("functions"), new double[]{1, 1});
        JsonArray pools = table.getAsJsonArray("pools");
        if (pools == null) return out;
        for (int pi = 0; pi < pools.size(); pi++) {
            if (!pools.get(pi).isJsonObject()) continue;
            JsonObject pool = pools.get(pi).getAsJsonObject();
            double rolls = avg(pool.get("rolls"), 1);
            JsonArray poolConds = new JsonArray();
            double poolChance = conditions(pool.getAsJsonArray("conditions"), poolConds);
            double[] poolCount = countOf(pool.getAsJsonArray("functions"), tableCount);
            List<Leaf> leaves = new ArrayList<>();
            JsonArray entries = pool.getAsJsonArray("entries");
            if (entries != null) for (JsonElement e : entries) flatten(e, 1, poolCount, poolConds, leaves);
            double total = 0;
            for (Leaf l : leaves) total += l.weight();
            if (total <= 0) total = 1;
            for (Leaf l : leaves) {
                if (l.id() == null) continue; // empty entry
                double perRoll = l.weight() / total * l.chance();
                Double p = l.known() ? poolChance * (1 - Math.pow(1 - Math.min(1, perRoll), Math.max(rolls, 0))) : null;
                out.add(new Drop(pi, l.kind(), l.id(), p, l.min(), l.max(),
                        l.conditions().isEmpty() ? null : l.conditions().toString()));
            }
        }
        return out;
    }

    private void flatten(JsonElement el, double chance, double[] count, JsonArray inheritedConds, List<Leaf> out) {
        if (!el.isJsonObject()) return;
        JsonObject e = el.getAsJsonObject();
        String type = str(e, "type");
        JsonArray conds = inheritedConds.deepCopy();
        double c = chance * conditions(e.getAsJsonArray("conditions"), conds);
        double weight = e.has("weight") ? avg(e.get("weight"), 1) : 1;
        double[] cnt = countOf(e.getAsJsonArray("functions"), count);
        if (type == null) type = "";
        switch (type) {
            case "minecraft:item" -> out.add(new Leaf("item", str(e, "name"), weight, c, cnt[0], cnt[1], conds, true));
            case "minecraft:tag" -> out.add(new Leaf("tag", str(e, "name"), weight, c, cnt[0], cnt[1], conds, true));
            case "minecraft:empty" -> out.add(new Leaf("empty", null, weight, c, 0, 0, conds, true));
            case "minecraft:loot_table" -> {
                JsonElement v = e.get("value");
                if (v != null && v.isJsonPrimitive()) out.add(new Leaf("table", v.getAsString(), weight, c, cnt[0], cnt[1], conds, true));
                else if (v != null && v.isJsonObject()) {
                    // Inline table: its drops become "other" leaves with this entry's weight.
                    for (Drop d : drops(v.getAsJsonObject()))
                        out.add(new Leaf(d.kind(), d.id(), weight, c * (d.probability() == null ? 1 : d.probability()),
                                d.min(), d.max(), conds, d.probability() != null));
                }
            }
            case "minecraft:alternatives", "minecraft:group", "minecraft:sequence" -> {
                JsonArray children = e.getAsJsonArray("children");
                if (children != null) for (JsonElement ch : children) flatten(ch, c, cnt, conds, out);
            }
            case "minecraft:dynamic" -> { /* block contents (shulker boxes etc.) */ }
            default -> {
                // Modded entry type: report items it mentions with the entry's weight but unknown probability.
                List<String> ids = new ArrayList<>();
                walker.walk(e, ref -> {
                    if (ref.registry().equals("item") && !ref.tag()) ids.add(ref.id());
                });
                if (ids.isEmpty()) out.add(new Leaf("other", null, weight, c, 0, 0, conds, false));
                for (String id : ids) out.add(new Leaf("item", id, weight, c, cnt[0], cnt[1], conds, false));
            }
        }
    }

    /** Multiplies random_chance conditions into the result and copies the others into {@code kept}. */
    private static double conditions(JsonArray conds, JsonArray kept) {
        double chance = 1;
        if (conds == null) return chance;
        for (JsonElement ce : conds) {
            if (!ce.isJsonObject()) continue;
            JsonObject c = ce.getAsJsonObject();
            String type = str(c, "condition");
            if ("minecraft:random_chance".equals(type)) chance *= avg(c.get("chance"), 1);
            else if ("minecraft:random_chance_with_enchanted_bonus".equals(type)) chance *= avg(c.get("unenchanted_chance"), 1);
            else kept.add(c);
        }
        return chance;
    }

    private static double[] countOf(JsonArray functions, double[] inherited) {
        double[] r = inherited.clone();
        if (functions == null) return r;
        for (JsonElement fe : functions) {
            if (!fe.isJsonObject()) continue;
            JsonObject f = fe.getAsJsonObject();
            if ("minecraft:set_count".equals(str(f, "function"))) {
                double[] mm = minMax(f.get("count"));
                if (mm == null) continue;
                boolean add = f.has("add") && f.get("add").getAsBoolean();
                r = add ? new double[]{r[0] + mm[0], r[1] + mm[1]} : mm;
            }
        }
        return r;
    }

    /** Average of a number provider, or {@code def} when it can't be evaluated statically. */
    static double avg(JsonElement p, double def) {
        double[] mm = minMax(p);
        if (mm == null) return def;
        return mm.length > 2 ? mm[2] : (mm[0] + mm[1]) / 2;
    }

    /** [min, max] or [min, max, avg] of a number provider; null if unknown. */
    static double[] minMax(JsonElement p) {
        if (p == null) return null;
        if (p instanceof JsonPrimitive prim && prim.isNumber()) {
            double v = prim.getAsDouble();
            return new double[]{v, v};
        }
        if (!p.isJsonObject()) return null;
        JsonObject o = p.getAsJsonObject();
        String type = str(o, "type");
        if (type == null) type = o.has("min") ? "minecraft:uniform" : o.has("value") ? "minecraft:constant" : "";
        switch (type) {
            case "minecraft:constant": {
                double[] v = minMax(o.get("value"));
                return v;
            }
            case "minecraft:uniform": {
                double[] lo = minMax(o.get("min")), hi = minMax(o.get("max"));
                if (lo == null || hi == null) return null;
                return new double[]{lo[0], hi[1]};
            }
            case "minecraft:binomial": {
                double[] n = minMax(o.get("n")), pp = minMax(o.get("p"));
                if (n == null || pp == null) return null;
                return new double[]{0, n[1], n[0] * pp[0]};
            }
            default:
                return null;
        }
    }

    private static String str(JsonObject o, String k) {
        JsonElement v = o.get(k);
        return v != null && v.isJsonPrimitive() ? v.getAsString() : null;
    }
}
