package dev.lasm.agentexporter;

import dev.lasm.agentexporter.client.ClientPass;
import dev.lasm.agentexporter.db.ExportDb;
import dev.lasm.agentexporter.export.ExportSession;
import dev.lasm.agentexporter.export.ServerPass;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.loading.FMLEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Runs the passes: server pass on the server thread, client pass on the render thread, writing on a worker thread. */
public final class ExportRunner {
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AgentExporter writer");
        t.setDaemon(true);
        return t;
    });

    public enum Scope { ALL, SERVER }

    /**
     * Starts an export. Must be called on the server thread. {@code report} receives progress lines (any thread);
     * {@code done} runs on the writer thread with null on success or the failure.
     */
    public static boolean start(MinecraftServer server, Scope scope, Consumer<String> report, Consumer<Throwable> done) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        Path out = Config.outputFile();
        ExportSession session = new ExportSession();
        session.meta("exported_at", java.time.Instant.now().toString());
        Consumer<String> progress = msg -> {
            AgentExporter.LOGGER.info("[export] {}", msg);
            report.accept(msg);
        };
        try {
            ServerPass.run(server, session, Config.INCLUDE_RAW_JSON.get(), progress);
        } catch (Throwable t) {
            RUNNING.set(false);
            done.accept(t);
            return true;
        }
        Runnable write = () -> WRITER.execute(() -> {
            Throwable failure = null;
            try {
                ExportDb.write(session, out, Config.analysisOptions(), progress);
                progress.accept("wrote " + out + " (" + Files.size(out) / (1024 * 1024) + " MiB)");
            } catch (Throwable t) {
                AgentExporter.LOGGER.error("Export write failed", t);
                failure = t;
            } finally {
                RUNNING.set(false);
            }
            done.accept(failure);
        });
        // Client pass only exists on a physical client running the integrated server.
        if (scope == Scope.ALL && FMLEnvironment.dist.isClient() && !server.isDedicatedServer()) ClientPass.start(session, progress, write);
        else write.run();
        return true;
    }

    /** Re-runs only the analysis on the existing export file. */
    public static boolean reanalyze(Consumer<String> report, Consumer<Throwable> done) {
        Path out = Config.outputFile();
        if (!Files.exists(out) || !RUNNING.compareAndSet(false, true)) return false;
        WRITER.execute(() -> {
            Throwable failure = null;
            try {
                ExportDb.reanalyze(out, Config.analysisOptions(), report);
            } catch (Throwable t) {
                failure = t;
            } finally {
                RUNNING.set(false);
            }
            done.accept(failure);
        });
        return true;
    }

    private ExportRunner() {}
}
