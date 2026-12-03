package dev.lasm.agentexporter.client;

import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import dev.lasm.agentexporter.AgentExporter;
import dev.lasm.agentexporter.Config;
import dev.lasm.agentexporter.export.ExportSession;
import dev.lasm.agentexporter.export.Stacks;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Client half of the export (creative tabs, JEI). Only touched from {@code ExportRunner} when running on a physical
 * client, so its client-only references never load on a dedicated server.
 */
public final class ClientPass {
    /** Schedules the client pass on the render thread; {@code then} runs afterwards (on the render thread). */
    public static void start(ExportSession s, Consumer<String> progress, Runnable then) {
        Minecraft mc = Minecraft.getInstance();
        mc.tell(() -> {
            if (mc.level == null || mc.player == null) {
                progress.accept("client: no world loaded, skipping client pass");
                then.run();
                return;
            }
            RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, mc.level.registryAccess());
            s.meta("language", mc.getLanguageManager().getSelected());
            try {
                creativeTabs(mc, s, ops);
            } catch (Throwable t) {
                AgentExporter.LOGGER.error("Creative tab export failed", t);
            }
            if (!ModList.get().isLoaded("jei")) {
                progress.accept("client: JEI not installed, skipping JEI pass");
                then.run();
                return;
            }
            JeiRunner.start(s, ops, progress, then);
        });
    }

    private static void creativeTabs(Minecraft mc, ExportSession s, RegistryOps<JsonElement> ops) {
        CreativeModeTabs.tryRebuildTabContents(mc.player.connection.enabledFeatures(), true, mc.level.registryAccess());
        for (CreativeModeTab tab : CreativeModeTabs.allTabs()) {
            if (tab.getType() != CreativeModeTab.Type.CATEGORY) continue;
            String id = String.valueOf(BuiltInRegistries.CREATIVE_MODE_TAB.getKey(tab));
            String title = tab.getDisplayName().getString();
            int idx = 0;
            for (ItemStack st : tab.getDisplayItems()) s.add("creative_tabs", id, title, idx++, Stacks.item(s, st, ops));
        }
    }

    private static final List<BooleanSupplier> TICKERS = new ArrayList<>();

    /** Called every client tick by {@code AgentExporterClient}; runs each ticker until it reports completion. */
    public static void tick() {
        if (!TICKERS.isEmpty()) TICKERS.removeIf(BooleanSupplier::getAsBoolean);
    }

    static void actionbar(String msg) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(Component.literal("[AgentExporter] " + msg), true);
    }

    /** Separate class so JEI types are only resolved when JEI is installed. */
    private static final class JeiRunner {
        static void start(ExportSession s, RegistryOps<JsonElement> ops, Consumer<String> progress, Runnable then) {
            var rt = JeiCapture.runtime;
            if (rt == null) {
                progress.accept("client: JEI runtime not available yet, skipping JEI pass");
                then.run();
                return;
            }
            JeiPass pass = new JeiPass(rt, s, ops, msg -> {
                AgentExporter.LOGGER.info(msg);
                actionbar(msg);
            });
            AgentExporter.LOGGER.info("JEI ingredient types: {}", JeiPass.describe(rt));
            try {
                pass.begin();
            } catch (Throwable t) {
                AgentExporter.LOGGER.error("JEI pass failed to start", t);
                then.run();
                return;
            }
            // One time slice per client tick (re-queueing with Minecraft.tell would run in the same frame).
            TICKERS.add(() -> {
                boolean finished;
                try {
                    finished = pass.step(System.currentTimeMillis() + Config.JEI_MILLIS_PER_TICK.get());
                } catch (Throwable t) {
                    AgentExporter.LOGGER.error("JEI pass failed", t);
                    finished = true;
                }
                if (finished) {
                    progress.accept("client: JEI pass done");
                    then.run();
                }
                return finished;
            });
        }
    }

    private ClientPass() {}
}
