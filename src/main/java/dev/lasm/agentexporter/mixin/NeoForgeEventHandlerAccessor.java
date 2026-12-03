package dev.lasm.agentexporter.mixin;

import net.neoforged.neoforge.common.NeoForgeEventHandler;
import net.neoforged.neoforge.common.loot.LootModifierManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Exposes NeoForge's package-private global loot modifier manager. */
@Mixin(value = NeoForgeEventHandler.class, remap = false)
public interface NeoForgeEventHandlerAccessor {
    @Invoker("getLootModifierManager")
    static LootModifierManager agentexporter$getLootModifierManager() {
        throw new AssertionError();
    }
}
