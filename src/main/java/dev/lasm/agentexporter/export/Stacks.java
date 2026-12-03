package dev.lasm.agentexporter.export;

import com.google.gson.JsonElement;
import com.mojang.serialization.DynamicOps;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

/** Turns stacks into resource rows. */
public final class Stacks {
    public static String components(DataComponentPatch patch, DynamicOps<JsonElement> ops) {
        if (patch.isEmpty()) return "";
        return DataComponentPatch.CODEC.encodeStart(ops, patch).result().map(JsonElement::toString).orElse("<unencodable>");
    }

    public static String itemId(ItemStack st) {
        return BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
    }

    public static int item(ExportSession s, ItemStack st, DynamicOps<JsonElement> ops) {
        return s.resource("item", itemId(st), components(st.getComponentsPatch(), ops));
    }

    public static int fluid(ExportSession s, FluidStack st, DynamicOps<JsonElement> ops) {
        return s.resource("fluid", BuiltInRegistries.FLUID.getKey(st.getFluid()).toString(), components(st.getComponentsPatch(), ops));
    }

    private Stacks() {}
}
