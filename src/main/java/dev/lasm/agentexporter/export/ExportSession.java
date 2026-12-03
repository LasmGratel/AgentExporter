package dev.lasm.agentexporter.export;

import dev.lasm.agentexporter.db.Schema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rows collected by the export passes, kept in memory until the writer thread puts them into SQLite.
 * Passes run one after the other (server, then client), but methods are synchronized so the order doesn't matter.
 */
public final class ExportSession {
    private final Map<String, List<Object[]>> rows = new LinkedHashMap<>();
    private final Map<String, Object[]> resources = new HashMap<>();
    private final Map<String, Integer> recipeIds = new HashMap<>();
    private final Map<String, String> meta = new LinkedHashMap<>();
    private int nextResource = 1, nextRecipe = 1, nextSlot = 1;
    private final Schema.Table resourceTable = Schema.get("resources");

    public synchronized void add(String table, Object... values) {
        Schema.Table t = Schema.get(table);
        if (values.length != t.columns().size())
            throw new IllegalArgumentException(table + ": expected " + t.columns().size() + " values, got " + values.length);
        rows.computeIfAbsent(table, k -> new ArrayList<>()).add(values);
    }

    public synchronized void meta(String key, Object value) {
        meta.put(key, String.valueOf(value));
    }

    /** Interns a resource and returns its pk. {@code components} is '' for a plain resource. */
    public synchronized int resource(String kind, String id, String components) {
        String c = components == null ? "" : components;
        String key = kind + '\u0000' + id + '\u0000' + c;
        Object[] row = resources.get(key);
        if (row == null) {
            row = new Object[resourceTable.columns().size()];
            row[0] = nextResource++;
            row[1] = kind;
            row[2] = id;
            row[3] = c;
            int colon = id.indexOf(':');
            row[4] = colon > 0 ? id.substring(0, colon) : "minecraft";
            resources.put(key, row);
        }
        return (Integer) row[0];
    }

    public int resource(String kind, String id) {
        return resource(kind, id, "");
    }

    /** Sets a column of a resource row unless it is already set (first writer wins, except when force is true). */
    public synchronized void resourceAttr(String kind, String id, String components, String column, Object value, boolean force) {
        resource(kind, id, components);
        Object[] row = resources.get(kind + '\u0000' + id + '\u0000' + (components == null ? "" : components));
        int i = resourceTable.indexOf(column);
        if (force || row[i] == null) row[i] = value;
    }

    public synchronized int recipe(String id, String source, String type, String serializer, Integer serverPk, String rawJson, String error) {
        int pk = nextRecipe++;
        String mod = id != null && id.contains(":") ? id.substring(0, id.indexOf(':'))
                : type != null && type.contains(":") ? type.substring(0, type.indexOf(':')) : null;
        add("recipes", pk, id, source, type, serializer, mod, serverPk, rawJson, error);
        if ("server".equals(source) && id != null) recipeIds.put(id, pk);
        return pk;
    }

    public synchronized Integer serverRecipePk(String id) {
        return id == null ? null : recipeIds.get(id);
    }

    public synchronized int slot(int recipePk, int idx, String role, String tagKind, String tag, Double amount, Double chance,
                                 String confidence, String name) {
        int pk = nextSlot++;
        add("recipe_slots", pk, recipePk, idx, role, tagKind, tag, amount, chance, confidence, name);
        return pk;
    }

    public void option(int slotPk, int resourcePk, Double amount) {
        add("slot_options", slotPk, resourcePk, amount);
    }

    public synchronized Map<String, List<Object[]>> rows() {
        Map<String, List<Object[]>> all = new LinkedHashMap<>(rows);
        all.put("resources", new ArrayList<>(resources.values()));
        List<Object[]> m = new ArrayList<>();
        meta.forEach((k, v) -> m.add(new Object[]{k, v}));
        all.put("meta", m);
        return all;
    }

    public synchronized int count(String table) {
        if (table.equals("resources")) return resources.size();
        List<Object[]> l = rows.get(table);
        return l == null ? 0 : l.size();
    }
}
