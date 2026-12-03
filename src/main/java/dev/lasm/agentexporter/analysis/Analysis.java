package dev.lasm.agentexporter.analysis;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Progression analysis over the exported graph. Pure JDBC (no Minecraft classes), so it can run on any export.
 *
 * <p>Resources are AND/OR-graph nodes: a recipe needs one option from every input slot (and one catalyst when its
 * category has catalysts) and yields its outputs. Every step costs 1, so tiers are computed breadth-first by layers,
 * which gives each resource its minimum depth from the seeds (Knuth's generalisation of Dijkstra with max as the
 * combining function).
 */
public final class Analysis {
    /**
     * @param excludedTypes recipe types / JEI categories left out (fuel, composting, info pages, ...)
     * @param extraSeeds    extra tier-0 resources as "kind:namespace:path" or "namespace:path" (= item)
     */
    public record Options(Set<String> excludedTypes, List<String> extraSeeds) {}

    private record Rec(int pk, String type, int[][] reqs, boolean catalystReq, int[] outputs) {}

    private final Connection c;
    private final Options options;
    private final Consumer<String> progress;

    private final Map<String, Integer> byKey = new HashMap<>();          // kind|id (plain) -> pk
    private final Map<String, int[]> tagMembers = new HashMap<>();       // kind|tag -> pks
    private final Map<Integer, String> resKind = new HashMap<>(), resId = new HashMap<>(), resMod = new HashMap<>();
    private final Set<Integer> plainItems = new HashSet<>();
    private final Map<Integer, String> itemBlock = new HashMap<>();      // item pk -> block id it places
    private int maxPk;

    private Analysis(Connection c, Options options, Consumer<String> progress) {
        this.c = c;
        this.options = options;
        this.progress = progress;
    }

    public static void run(Connection c, Options options, Consumer<String> progress) throws SQLException {
        new Analysis(c, options, progress).run();
    }

    private void run() throws SQLException {
        loadResources();
        loadTags();
        List<Rec> recipes = loadRecipes();
        progress.accept("analysis: " + recipes.size() + " recipes");

        int n = maxPk + 1;
        int[] tier = new int[n];
        Arrays.fill(tier, Integer.MAX_VALUE);
        String[] source = new String[n];
        int[] best = new int[n];
        double[] lootP = new double[n];
        int[] lootSources = new int[n];
        boolean[] boss = new boolean[n];
        Arrays.fill(lootP, -1);

        // --- seeds ---
        List<Integer> layer = new ArrayList<>();
        LootGraph loot = new LootGraph();
        loot.load();
        for (var e : loot.seedTables().entrySet()) {
            String table = e.getKey();
            boolean isBoss = e.getValue();
            Map<Integer, Double> drops = loot.expand(table);
            for (var d : drops.entrySet()) {
                int r = d.getKey();
                seed(r, "loot:" + table, tier, source, layer);
                double p = d.getValue() == null ? -1 : d.getValue();
                lootP[r] = Math.max(lootP[r], p);
                lootSources[r]++;
                if (isBoss) boss[r] = true;
            }
        }
        // Worldgen blocks: their drops, and fluids whose block generates.
        Map<String, Integer> fluidByBlock = new HashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pk, block FROM resources WHERE kind='fluid' AND block IS NOT NULL")) {
            while (rs.next()) fluidByBlock.put(rs.getString(2), rs.getInt(1));
        }
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT DISTINCT block FROM worldgen_blocks")) {
            while (rs.next()) {
                String block = rs.getString(1);
                Integer fl = fluidByBlock.get(block);
                if (fl != null) seed(fl, "worldgen:" + block, tier, source, layer);
                String table = loot.blockTable.get(block);
                if (table != null) for (int r : loot.expand(table).keySet()) seed(r, "worldgen:" + block, tier, source, layer);
            }
        }
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT DISTINCT m.modifier_id, r.pk FROM loot_modifier_refs m JOIN resources r ON r.kind='item' AND r.id=m.ref_id AND r.components='' WHERE m.registry='item' AND m.is_tag=0")) {
            while (rs.next()) seed(rs.getInt(2), "loot_modifier:" + rs.getString(1), tier, source, layer);
        }
        for (String s : options.extraSeeds()) {
            String[] p = s.split(":");
            String kind = p.length == 3 ? p[0] : "item";
            String id = p.length == 3 ? p[1] + ":" + p[2] : s;
            Integer r = byKey.get(kind + "|" + id);
            if (r != null) seed(r, "config", tier, source, layer);
        }
        // Zero-requirement recipes (JEI sources such as JER drops) seed their outputs.
        for (Rec r : recipes) if (r.reqs().length == 0) for (int o : r.outputs()) seed(o, "jei:" + r.type(), tier, source, layer);

        // Implicit "place the block and break it" steps (crops, saplings, ...): item -> its block's drops.
        List<Rec> all = new ArrayList<>(recipes);
        for (var e : itemBlock.entrySet()) {
            String table = loot.blockTable.get(e.getValue());
            if (table == null) continue;
            Map<Integer, Double> drops = loot.expand(table);
            drops.remove(e.getKey());
            if (drops.isEmpty()) continue;
            all.add(new Rec(-e.getKey(), "place_and_break", new int[][]{{e.getKey()}}, false,
                    drops.keySet().stream().mapToInt(Integer::intValue).toArray()));
        }

        // --- breadth-first layering ---
        long[][] occ = new long[n][];  // resource -> packed (recipe index << 20 | requirement index)
        int[] occLen = new int[n];
        int[] remaining = new int[all.size()];
        int[][] chosen = new int[all.size()][];
        for (int ri = 0; ri < all.size(); ri++) {
            Rec r = all.get(ri);
            remaining[ri] = r.reqs().length;
            chosen[ri] = new int[r.reqs().length];
            Arrays.fill(chosen[ri], -1);
            for (int qi = 0; qi < r.reqs().length; qi++)
                for (int x : r.reqs()[qi]) {
                    if (occ[x] == null) occ[x] = new long[4];
                    else if (occLen[x] == occ[x].length) occ[x] = Arrays.copyOf(occ[x], occ[x].length * 2);
                    occ[x][occLen[x]++] = ((long) ri << 20) | qi;
                }
        }
        Rec[] bestRec = new Rec[n];
        int[] bestIdx = new int[n];
        Arrays.fill(bestIdx, -1);
        boolean[] done = new boolean[n];
        int t = 0;
        while (!layer.isEmpty()) {
            List<Integer> next = new ArrayList<>();
            for (int x : layer) {
                if (done[x] || tier[x] != t) continue;
                done[x] = true;
                for (int oi = 0; oi < occLen[x]; oi++) {
                    int ri = (int) (occ[x][oi] >>> 20), qi = (int) (occ[x][oi] & 0xFFFFF);
                    if (chosen[ri][qi] != -1) continue;
                    chosen[ri][qi] = x;
                    if (--remaining[ri] == 0) {
                        Rec r = all.get(ri);
                        for (int out : r.outputs()) {
                            if (tier[out] > t + 1) {
                                tier[out] = t + 1;
                                bestRec[out] = r;
                                bestIdx[out] = ri;
                                source[out] = r.pk() < 0 ? "place_and_break:" + resId.get(-r.pk()) : "recipe";
                                next.add(out);
                            }
                        }
                    }
                }
            }
            layer = next;
            t++;
        }
        progress.accept("analysis: max tier " + (t - 1));

        // --- producers / consumers ---
        int[] producers = new int[n], consumers = new int[n];
        for (Rec r : recipes) {
            for (int o : distinct(r.outputs())) producers[o]++;
            Set<Integer> ins = new HashSet<>();
            for (int qi = 0; qi < r.reqs().length; qi++) {
                if (r.catalystReq() && qi == r.reqs().length - 1) continue;
                for (int x : r.reqs()[qi]) ins.add(x);
            }
            for (int x : ins) consumers[x]++;
        }

        // --- write ---
        try (Statement st = c.createStatement()) {
            st.execute("DELETE FROM resource_stats");
            st.execute("DELETE FROM best_inputs");
            st.execute("DELETE FROM mod_stats");
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO resource_stats VALUES (?,?,?,?,?,?,?,?,?)")) {
            for (int r : resKind.keySet()) {
                ps.setInt(1, r);
                ps.setObject(2, tier[r] == Integer.MAX_VALUE ? null : tier[r]);
                ps.setString(3, source[r]);
                ps.setObject(4, bestRec[r] != null && bestRec[r].pk() > 0 ? bestRec[r].pk() : null);
                ps.setInt(5, producers[r]);
                ps.setInt(6, consumers[r]);
                ps.setObject(7, lootP[r] < 0 ? null : lootP[r]);
                ps.setInt(8, lootSources[r]);
                ps.setInt(9, boss[r] ? 1 : 0);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        Set<Integer> written = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO best_inputs VALUES (?,?,?)")) {
            for (int r = 0; r < n; r++) {
                if (bestRec[r] == null || bestRec[r].pk() < 0 || !written.add(bestRec[r].pk())) continue;
                Rec rec = bestRec[r];
                int[] ch = chosen[bestIdx[r]];
                for (int qi = 0; qi < ch.length; qi++) {
                    if (ch[qi] < 0) continue;
                    ps.setInt(1, rec.pk());
                    ps.setString(2, rec.catalystReq() && qi == ch.length - 1 ? "catalyst" : "input");
                    ps.setInt(3, ch[qi]);
                    ps.addBatch();
                }
            }
            ps.executeBatch();
        }
        writeModStats(tier, recipes);
    }

    private static int[] distinct(int[] a) {
        return Arrays.stream(a).distinct().toArray();
    }

    private void seed(int r, String how, int[] tier, String[] source, List<Integer> layer) {
        if (tier[r] == 0) return;
        tier[r] = 0;
        source[r] = "seed:" + how;
        layer.add(r);
    }

    private void loadResources() throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pk, kind, id, components, mod, block FROM resources")) {
            while (rs.next()) {
                int pk = rs.getInt(1);
                String kind = rs.getString(2), id = rs.getString(3), comps = rs.getString(4);
                maxPk = Math.max(maxPk, pk);
                resKind.put(pk, kind);
                resId.put(pk, id);
                resMod.put(pk, rs.getString(5));
                if (comps.isEmpty()) {
                    byKey.put(kind + "|" + id, pk);
                    if (kind.equals("item")) {
                        plainItems.add(pk);
                        if (rs.getString(6) != null) itemBlock.put(pk, rs.getString(6));
                    }
                }
            }
        }
    }

    private void loadTags() throws SQLException {
        Map<String, List<Integer>> m = new HashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT t.registry, t.tag, r.pk FROM tags t JOIN resources r ON r.kind = t.registry AND r.id = t.member AND r.components = ''")) {
            while (rs.next()) m.computeIfAbsent(rs.getString(1) + "|" + rs.getString(2), k -> new ArrayList<>()).add(rs.getInt(3));
        }
        m.forEach((k, v) -> tagMembers.put(k, v.stream().mapToInt(Integer::intValue).toArray()));
    }

    private int[] slotResources(String tagKind, String tag, List<Integer> opts) {
        if (tag != null) return tagMembers.getOrDefault((tagKind == null ? "item" : tagKind) + "|" + tag, new int[0]);
        return opts.stream().mapToInt(Integer::intValue).toArray();
    }

    private List<Rec> loadRecipes() throws SQLException {
        // Catalysts per category.
        Map<String, List<Integer>> catalysts = new HashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT category_uid, resource_pk FROM category_catalysts")) {
            while (rs.next()) catalysts.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getInt(2));
        }
        // Server recipes that JEI also shows are represented by the JEI row.
        Set<Integer> twinned = new HashSet<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT DISTINCT server_pk FROM recipes WHERE server_pk IS NOT NULL")) {
            while (rs.next()) twinned.add(rs.getInt(1));
        }
        Map<Integer, String[]> recipes = new LinkedHashMap<>(); // pk -> {source, type}
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pk, source, type, server_pk FROM recipes")) {
            while (rs.next()) {
                int pk = rs.getInt(1);
                String type = rs.getString(3);
                if (twinned.contains(pk) || options.excludedTypes().contains(type)) continue;
                recipes.put(pk, new String[]{rs.getString(2), type});
            }
        }
        // Slots and options.
        Map<Integer, List<Object[]>> slots = new HashMap<>(); // recipe -> [role, tagKind, tag, List<Integer> opts]
        Map<Integer, Object[]> slotByPk = new HashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pk, recipe_pk, role, tag_kind, tag FROM recipe_slots ORDER BY recipe_pk, idx")) {
            while (rs.next()) {
                if (!recipes.containsKey(rs.getInt(2))) continue;
                Object[] s = {rs.getString(3), rs.getString(4), rs.getString(5), new ArrayList<Integer>()};
                slots.computeIfAbsent(rs.getInt(2), k -> new ArrayList<>()).add(s);
                slotByPk.put(rs.getInt(1), s);
            }
        }
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT slot_pk, resource_pk FROM slot_options")) {
            while (rs.next()) {
                Object[] s = slotByPk.get(rs.getInt(1));
                if (s != null) {
                    @SuppressWarnings("unchecked") List<Integer> l = (List<Integer>) s[3];
                    l.add(rs.getInt(2));
                }
            }
        }
        List<Rec> out = new ArrayList<>();
        for (var e : recipes.entrySet()) {
            int pk = e.getKey();
            String src = e.getValue()[0], type = e.getValue()[1];
            List<int[]> reqs = new ArrayList<>();
            List<Integer> outs = new ArrayList<>();
            Set<Integer> cat = new HashSet<>(catalysts.getOrDefault(type, List.of()));
            boolean hasInputSlot = false;
            for (Object[] s : slots.getOrDefault(pk, List.of())) {
                @SuppressWarnings("unchecked") List<Integer> opts = (List<Integer>) s[3];
                int[] res = slotResources((String) s[1], (String) s[2], opts);
                switch ((String) s[0]) {
                    case "input" -> {
                        hasInputSlot = true;
                        if (res.length > 0) reqs.add(res);
                        else reqs.add(new int[0]); // unsatisfiable (empty tag) -> recipe never fires
                    }
                    case "output" -> {
                        for (int r : res) outs.add(r);
                    }
                    case "catalyst" -> {
                        for (int r : res) cat.add(r);
                    }
                    default -> {}
                }
            }
            if (outs.isEmpty()) continue;
            // A server recipe whose inputs couldn't be read is not evidence of a free source.
            if (!hasInputSlot && src.equals("server")) continue;
            boolean catalystReq = !cat.isEmpty();
            if (catalystReq) reqs.add(cat.stream().mapToInt(Integer::intValue).toArray());
            out.add(new Rec(pk, type, reqs.toArray(new int[0][]), catalystReq, outs.stream().mapToInt(Integer::intValue).toArray()));
        }
        return out;
    }

    private void writeModStats(int[] tier, List<Rec> recipes) throws SQLException {
        Map<String, List<Integer>> tiers = new HashMap<>();
        Map<String, Integer> items = new HashMap<>();
        Map<String, Set<Integer>> recs = new HashMap<>();
        Set<Integer> registered = new HashSet<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT pk FROM resources WHERE kind='item' AND components='' AND in_registry=1")) {
            while (rs.next()) registered.add(rs.getInt(1));
        }
        for (int r : registered) {
            String mod = resMod.get(r);
            items.merge(mod, 1, Integer::sum);
            if (tier[r] != Integer.MAX_VALUE) tiers.computeIfAbsent(mod, k -> new ArrayList<>()).add(tier[r]);
        }
        for (Rec r : recipes) for (int o : r.outputs()) if (registered.contains(o)) recs.computeIfAbsent(resMod.get(o), k -> new HashSet<>()).add(r.pk());
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO mod_stats VALUES (?,?,?,?,?,?,?)")) {
            for (var e : items.entrySet()) {
                List<Integer> ts = tiers.getOrDefault(e.getKey(), new ArrayList<>());
                ts.sort(null);
                ps.setString(1, e.getKey());
                ps.setInt(2, e.getValue());
                ps.setInt(3, ts.size());
                ps.setObject(4, ts.isEmpty() ? null : ts.get(0));
                ps.setObject(5, ts.isEmpty() ? null : ts.get(ts.size() / 2));
                ps.setObject(6, ts.isEmpty() ? null : ts.get(ts.size() - 1));
                ps.setInt(7, recs.getOrDefault(e.getKey(), Set.of()).size());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    /** Loot tables, their drops and references between them. */
    private final class LootGraph {
        record D(String kind, Integer res, String tag, String ref, Double p) {}

        final Map<String, List<D>> drops = new HashMap<>();
        final Map<String, String> kind = new HashMap<>();
        final Map<String, String> blockTable = new HashMap<>();
        final Map<String, Boolean> bossTables = new HashMap<>();
        final Map<String, Map<Integer, Double>> memo = new HashMap<>();

        void load() throws SQLException {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT id, kind, owner FROM loot_tables")) {
                while (rs.next()) {
                    kind.put(rs.getString(1), rs.getString(2));
                    if ("block".equals(rs.getString(2)) && rs.getString(3) != null) blockTable.put(rs.getString(3), rs.getString(1));
                }
            }
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT loot_table, is_boss FROM entities")) {
                while (rs.next()) bossTables.put(rs.getString(1), rs.getInt(2) == 1);
            }
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT table_id, entry_kind, resource_pk, tag, ref_table, probability FROM loot_drops")) {
                while (rs.next()) {
                    Integer res = (Integer) rs.getObject(3);
                    Double p = rs.getObject(6) == null ? null : rs.getDouble(6);
                    drops.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new D(rs.getString(2), res, rs.getString(4), rs.getString(5), p));
                }
            }
        }

        /** Non-block tables (entity, chest, fishing, archaeology, ...) -> is a boss table. */
        Map<String, Boolean> seedTables() {
            Map<String, Boolean> m = new LinkedHashMap<>();
            for (var e : kind.entrySet()) {
                if ("block".equals(e.getValue())) continue;
                m.put(e.getKey(), bossTables.getOrDefault(e.getKey(), false));
            }
            return m;
        }

        /** Resources a table can give (following references), with the best probability (null = unknown). */
        Map<Integer, Double> expand(String table) {
            Map<Integer, Double> cached = memo.get(table);
            if (cached != null) return new HashMap<>(cached);
            Map<Integer, Double> out = new HashMap<>();
            memo.put(table, out); // guards cycles
            for (D d : drops.getOrDefault(table, List.of())) {
                switch (d.kind()) {
                    case "item" -> {
                        if (d.res() != null) merge(out, d.res(), d.p());
                    }
                    case "tag" -> {
                        for (int r : tagMembers.getOrDefault("item|" + d.tag(), new int[0])) merge(out, r, d.p());
                    }
                    case "table" -> {
                        if (d.ref() == null) break;
                        for (var e : expand(d.ref()).entrySet())
                            merge(out, e.getKey(), d.p() == null || e.getValue() == null ? null : d.p() * e.getValue());
                    }
                    default -> {}
                }
            }
            return new HashMap<>(out);
        }

        private void merge(Map<Integer, Double> m, int r, Double p) {
            if (!m.containsKey(r)) m.put(r, p);
            else {
                Double old = m.get(r);
                if (old == null || (p != null && p > old)) m.put(r, p);
            }
        }
    }
}
