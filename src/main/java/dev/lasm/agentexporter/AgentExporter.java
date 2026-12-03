package dev.lasm.agentexporter;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.gametest.GameTestHooks;
import org.slf4j.Logger;

import java.util.function.Consumer;

/**
 * Agent Exporter: dumps the game's recipes, loot, advancements, worldgen and JEI data into a SQLite database for
 * quest-book design. Run {@code /agentexport} in a singleplayer world.
 */
@Mod(AgentExporter.MODID)
public class AgentExporter {
    public static final String MODID = "agentexporter";
    public static final Logger LOGGER = LogUtils.getLogger();

    public AgentExporter(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.COMMON, Config.SPEC);
        NeoForge.EVENT_BUS.addListener(this::registerCommands);
        NeoForge.EVENT_BUS.addListener(this::serverStarted);
    }

    private void registerCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> d = event.getDispatcher();
        d.register(Commands.literal("agentexport").requires(s -> s.hasPermission(2))
                .executes(ctx -> export(ctx.getSource(), ExportRunner.Scope.ALL))
                .then(Commands.literal("all").executes(ctx -> export(ctx.getSource(), ExportRunner.Scope.ALL)))
                .then(Commands.literal("server").executes(ctx -> export(ctx.getSource(), ExportRunner.Scope.SERVER)))
                .then(Commands.literal("analyze").executes(ctx -> {
                    CommandSourceStack src = ctx.getSource();
                    boolean ok = ExportRunner.reanalyze(reporter(src), done(src));
                    if (!ok) src.sendFailure(Component.literal("No export to analyze, or an export is running"));
                    return ok ? 1 : 0;
                })));
    }

    private static int export(CommandSourceStack src, ExportRunner.Scope scope) {
        src.sendSystemMessage(Component.literal("[AgentExporter] exporting..."));
        boolean started = ExportRunner.start(src.getServer(), scope, reporter(src), done(src));
        if (!started) src.sendFailure(Component.literal("An export is already running"));
        return started ? 1 : 0;
    }

    /** Sends the coarse progress lines to the command source on the server thread. */
    private static Consumer<String> reporter(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        return msg -> {
            if (msg.startsWith("server:") || msg.startsWith("client:") || msg.startsWith("wrote") || msg.startsWith("analysis"))
                server.execute(() -> src.sendSystemMessage(Component.literal("[AgentExporter] " + msg)));
        };
    }

    private static Consumer<Throwable> done(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        return t -> server.execute(() -> {
            if (t == null) src.sendSystemMessage(Component.literal("[AgentExporter] done: " + Config.outputFile()));
            else src.sendFailure(Component.literal("[AgentExporter] failed: " + t));
        });
    }

    private void serverStarted(ServerStartedEvent event) {
        if (!Config.AUTO_EXPORT.get() || GameTestHooks.isGametestServer()) return;
        MinecraftServer server = event.getServer();
        ExportRunner.start(server, ExportRunner.Scope.SERVER, msg -> {}, t -> {
            if (t != null) LOGGER.error("Automatic export failed", t);
            if (Config.HALT_AFTER_AUTO_EXPORT.get()) server.execute(() -> server.halt(false));
        });
    }
}
