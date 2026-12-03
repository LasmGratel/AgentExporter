package dev.lasm.agentexporter.client;

import com.google.gson.JsonElement;
import com.mojang.serialization.DynamicOps;
import dev.lasm.agentexporter.AgentExporter;
import dev.lasm.agentexporter.Config;
import dev.lasm.agentexporter.export.ExportSession;
import dev.lasm.agentexporter.export.Stacks;
import mezz.jei.api.gui.IRecipeLayoutDrawable;
import mezz.jei.api.gui.ingredient.IRecipeSlotView;
import mezz.jei.api.ingredients.IIngredientHelper;
import mezz.jei.api.ingredients.IIngredientType;
import mezz.jei.api.ingredients.ITypedIngredient;
import mezz.jei.api.ingredients.subtypes.UidContext;
import mezz.jei.api.recipe.IFocusGroup;
import mezz.jei.api.recipe.IRecipeManager;
import mezz.jei.api.recipe.RecipeType;
import mezz.jei.api.recipe.category.IRecipeCategory;
import mezz.jei.api.recipe.vanilla.IJeiIngredientInfoRecipe;
import mezz.jei.api.runtime.IIngredientManager;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Exports JEI's view of every recipe: per-slot inputs/outputs/catalysts for every category, including recipes that
 * don't exist in the server recipe manager. Runs on the render thread in time slices.
 */
final class JeiPass {
    private final IJeiRuntime rt;
    private final ExportSession s;
    private final DynamicOps<JsonElement> ops;
    private final Consumer<String> progress;
    private final IRecipeManager rm;
    private final IIngredientManager im;
    private final IFocusGroup empty;
    private final Set<String> skip = new HashSet<>(Config.JEI_SKIP_CATEGORIES.get());
    private final int cap = Config.JEI_MAX_RECIPES_PER_CATEGORY.get();

    private Iterator<IRecipeCategory<?>> categories;
    private Work<?> current;
    private int totalRecipes, totalErrors;

    JeiPass(IJeiRuntime rt, ExportSession s, DynamicOps<JsonElement> ops, Consumer<String> progress) {
        this.rt = rt;
        this.s = s;
        this.ops = ops;
        this.progress = progress;
        this.rm = rt.getRecipeManager();
        this.im = rt.getIngredientManager();
        this.empty = rt.getJeiHelpers().getFocusFactory().getEmptyFocusGroup();
    }

    /** Ingredient list, names and visibility; then prepares the category iteration. */
    void begin() {
        Set<Item> visible = new HashSet<>();
        for (ItemStack st : im.getAllItemStacks()) visible.add(st.getItem());
        for (Item item : BuiltInRegistries.ITEM)
            s.resourceAttr("item", BuiltInRegistries.ITEM.getKey(item).toString(), "", "jei_visible", visible.contains(item) ? 1 : 0, true);
        for (IIngredientType<?> type : im.getRegisteredIngredientTypes()) ingredientList(type);
        List<IRecipeCategory<?>> cats = rm.createRecipeCategoryLookup().get().collect(Collectors.toList());
        progress.accept("jei: " + cats.size() + " categories");
        categories = cats.iterator();
        s.meta("jei_pass", "yes");
    }

    private <T> void ingredientList(IIngredientType<T> type) {
        IIngredientHelper<T> helper = im.getIngredientHelper(type);
        for (ITypedIngredient<T> ti : im.getAllTypedIngredients(type)) {
            try {
                Res r = res(ti);
                if (r == null) continue;
                s.resourceAttr(r.kind, r.id, r.components, "name", helper.getDisplayName(ti.getIngredient()), false);
                s.resourceAttr(r.kind, r.id, r.components, "jei_visible", 1, true);
            } catch (Throwable t) {
                // a broken ingredient shouldn't stop the export
            }
        }
    }

    /** Runs until the time budget is spent. Returns true when finished. */
    boolean step(long deadline) {
        while (System.currentTimeMillis() < deadline) {
            if (current == null || !current.it.hasNext()) {
                if (current != null) current.finish();
                if (!categories.hasNext()) {
                    s.meta("jei_recipes", totalRecipes);
                    s.meta("jei_errors", totalErrors);
                    return true;
                }
                current = start(categories.next());
                continue;
            }
            current.next();
        }
        return false;
    }

    private <T> Work<T> start(IRecipeCategory<T> cat) {
        return new Work<>(cat);
    }

    private final class Work<T> {
        final IRecipeCategory<T> cat;
        final RecipeType<T> type;
        final String uid;
        final Iterator<T> it;
        final int total;
        int exported, errors;
        final boolean info;

        Work(IRecipeCategory<T> cat) {
            this.cat = cat;
            this.type = cat.getRecipeType();
            this.uid = type.getUid().toString();
            List<T> recipes = skip.contains(uid) ? List.of() : rm.createRecipeLookup(type).get().collect(Collectors.toList());
            this.total = skip.contains(uid) ? -1 : recipes.size();
            this.it = recipes.subList(0, Math.min(cap, recipes.size())).iterator();
            this.info = IJeiIngredientInfoRecipe.class.isAssignableFrom(type.getRecipeClass());
            int idx = 0;
            for (ITypedIngredient<?> c : rm.createRecipeCatalystLookup(type).get().toList()) {
                Res r = res(c);
                if (r != null) s.add("category_catalysts", uid, idx++, r.pk);
            }
            progress.accept("jei: " + uid + " (" + recipes.size() + ")");
        }

        void next() {
            T recipe = it.next();
            try {
                if (info && recipe instanceof IJeiIngredientInfoRecipe ir) {
                    String text = ir.getDescription().stream().map(FormattedText::getString).collect(Collectors.joining("\n"));
                    for (ITypedIngredient<?> ti : ir.getIngredients()) {
                        Res r = res(ti);
                        if (r != null) s.add("jei_info", r.pk, text);
                    }
                    exported++;
                    return;
                }
                ResourceLocation id = cat.getRegistryName(recipe);
                String sid = id == null ? null : id.toString();
                Optional<IRecipeLayoutDrawable<T>> layout = rm.createRecipeLayoutDrawable(cat, recipe, empty);
                if (layout.isEmpty()) {
                    errors++;
                    s.recipe(sid, "jei", uid, null, s.serverRecipePk(sid), null, "layout failed");
                    return;
                }
                int pk = s.recipe(sid, "jei", uid, null, s.serverRecipePk(sid), null, null);
                int idx = 0;
                for (IRecipeSlotView view : layout.get().getRecipeSlotsView().getSlotViews()) {
                    String role = view.getRole().name().toLowerCase(Locale.ROOT);
                    List<ITypedIngredient<?>> all = view.getAllIngredients().toList();
                    if (all.isEmpty()) continue;
                    String slotName = view.getSlotName().orElse(null);
                    Optional<TagKey<?>> tag = view.getTagKey();
                    if (tag.isPresent()) {
                        Res first = res(all.get(0));
                        s.slot(pk, idx++, role, tag.get().registry().location().getPath(), tag.get().location().toString(),
                                first == null ? null : first.amount, null, "api", slotName);
                        continue;
                    }
                    int slot = s.slot(pk, idx++, role, null, null, null, null, "api", slotName);
                    Set<Integer> seen = new HashSet<>();
                    for (ITypedIngredient<?> ti : all) {
                        Res r = res(ti);
                        if (r != null && seen.add(r.pk)) s.option(slot, r.pk, r.amount);
                    }
                }
                exported++;
            } catch (Throwable t) {
                errors++;
                if (errors <= 3) AgentExporter.LOGGER.warn("JEI recipe in {} failed: {}", uid, t.toString());
            }
        }

        void finish() {
            totalRecipes += exported;
            totalErrors += errors;
            s.add("categories", uid, cat.getTitle().getString(), type.getUid().getNamespace(), type.getRecipeClass().getName(),
                    total, exported, errors);
        }
    }

    private record Res(int pk, String kind, String id, String components, Double amount) {}

    private <T> Res res(ITypedIngredient<T> ti) {
        T ing = ti.getIngredient();
        if (ing instanceof ItemStack st) {
            if (st.isEmpty()) return null;
            String comps = Stacks.components(st.getComponentsPatch(), ops);
            return new Res(Stacks.item(s, st, ops), "item", Stacks.itemId(st), comps, (double) st.getCount());
        }
        if (ing instanceof FluidStack fs) {
            if (fs.isEmpty()) return null;
            String id = BuiltInRegistries.FLUID.getKey(fs.getFluid()).toString();
            String comps = Stacks.components(fs.getComponentsPatch(), ops);
            return new Res(Stacks.fluid(s, fs, ops), "fluid", id, comps, (double) fs.getAmount());
        }
        IIngredientHelper<T> helper = im.getIngredientHelper(ti.getType());
        ResourceLocation rl = helper.getResourceLocation(ing);
        if (rl == null) return null;
        String kind = kindOf(ti.getType());
        String uid = String.valueOf(helper.getUid(ing, UidContext.Ingredient));
        String wildcard = String.valueOf(helper.getGroupingUid(ing));
        String comps = uid.equals(wildcard) ? "" : uid;
        int pk = s.resource(kind, rl.toString(), comps);
        if (comps.isEmpty()) s.resourceAttr(kind, rl.toString(), "", "name", helper.getDisplayName(ing), false);
        return new Res(pk, kind, rl.toString(), comps, (double) helper.getAmount(ing));
    }

    /** ItemStack -> item, FluidStack -> fluid, ChemicalStack -> chemical, else the class name in lower case. */
    static String kindOf(IIngredientType<?> type) {
        String n = type.getIngredientClass().getSimpleName().toLowerCase(Locale.ROOT);
        if (n.endsWith("stack") && n.length() > 5) n = n.substring(0, n.length() - 5);
        return n.isEmpty() ? type.getUid() : n;
    }

    static List<String> describe(IJeiRuntime rt) {
        List<String> out = new ArrayList<>();
        for (IIngredientType<?> t : rt.getIngredientManager().getRegisteredIngredientTypes()) out.add(kindOf(t) + "=" + t.getUid());
        return out;
    }
}
