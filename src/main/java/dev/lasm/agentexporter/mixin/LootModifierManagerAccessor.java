package dev.lasm.agentexporter.mixin;

import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.common.loot.IGlobalLootModifier;
import net.neoforged.neoforge.common.loot.LootModifierManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** Gives the ids of the loaded global loot modifiers (the public getter only returns the values). */
@Mixin(value = LootModifierManager.class, remap = false)
public interface LootModifierManagerAccessor {
    @Accessor("registeredLootModifiers")
    Map<ResourceLocation, IGlobalLootModifier> agentexporter$getModifiers();
}
