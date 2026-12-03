package dev.lasm.agentexporter.client;

import dev.lasm.agentexporter.AgentExporter;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.resources.ResourceLocation;

/** Keeps the JEI runtime for the export. Only loaded by JEI (and by {@link JeiPass} once JEI is known to be present). */
@JeiPlugin
public final class JeiCapture implements IModPlugin {
    static volatile IJeiRuntime runtime;

    @Override
    public ResourceLocation getPluginUid() {
        return ResourceLocation.fromNamespaceAndPath(AgentExporter.MODID, "export");
    }

    @Override
    public void onRuntimeAvailable(IJeiRuntime jeiRuntime) {
        runtime = jeiRuntime;
    }

    @Override
    public void onRuntimeUnavailable() {
        runtime = null;
    }
}
