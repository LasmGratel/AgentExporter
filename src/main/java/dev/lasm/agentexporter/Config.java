package dev.lasm.agentexporter;

import dev.lasm.agentexporter.analysis.Analysis;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

public class Config {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.ConfigValue<String> OUTPUT_DIR = BUILDER
            .comment("Directory (relative to the game directory) for export.sqlite and its README.md")
            .define("outputDir", "agentexporter");

    public static final ModConfigSpec.BooleanValue INCLUDE_RAW_JSON = BUILDER
            .comment("Store the full JSON of every recipe and loot table (makes the database several times larger)")
            .define("includeRawJson", true);

    public static final ModConfigSpec.BooleanValue AUTO_EXPORT = BUILDER
            .comment("Run the server-side export (no JEI pass) when a server starts. For headless dedicated-server runs.")
            .define("autoExportOnServerStart", false);

    public static final ModConfigSpec.BooleanValue HALT_AFTER_AUTO_EXPORT = BUILDER
            .comment("Stop the server after an automatic export finishes")
            .define("haltAfterAutoExport", false);

    public static final ModConfigSpec.ConfigValue<List<? extends String>> JEI_SKIP_CATEGORIES = BUILDER
            .comment("JEI category uids not to export")
            .defineListAllowEmpty("jeiSkipCategories", List.of(), () -> "", o -> o instanceof String);

    public static final ModConfigSpec.IntValue JEI_MAX_RECIPES_PER_CATEGORY = BUILDER
            .comment("Cap on recipes exported per JEI category (some categories enumerate huge numbers of variants)")
            .defineInRange("jeiMaxRecipesPerCategory", 100_000, 1, Integer.MAX_VALUE);

    public static final ModConfigSpec.IntValue JEI_MILLIS_PER_TICK = BUILDER
            .comment("Time budget per client tick for the JEI pass, so the game stays responsive")
            .defineInRange("jeiMillisPerTick", 40, 5, 1000);

    public static final ModConfigSpec.ConfigValue<List<? extends String>> ANALYSIS_EXCLUDED_TYPES = BUILDER
            .comment("Recipe types / JEI categories ignored by the tier analysis (they don't make things)")
            .defineListAllowEmpty("analysisExcludedTypes", List.of("minecraft:fuel", "minecraft:compostable", "jei:information",
                    "minecraft:anvil", "minecraft:grindstone"), () -> "", o -> o instanceof String);

    public static final ModConfigSpec.ConfigValue<List<? extends String>> ANALYSIS_EXTRA_SEEDS = BUILDER
            .comment("Extra tier-0 resources: 'namespace:path' for items or 'kind:namespace:path' (fluid:minecraft:water)")
            .defineListAllowEmpty("analysisExtraSeeds", List.of(), () -> "", o -> o instanceof String);

    static final ModConfigSpec SPEC = BUILDER.build();

    public static Path outputFile() {
        return FMLPaths.GAMEDIR.get().resolve(OUTPUT_DIR.get()).resolve("export.sqlite");
    }

    public static Analysis.Options analysisOptions() {
        return new Analysis.Options(new HashSet<>(ANALYSIS_EXCLUDED_TYPES.get()), List.copyOf(ANALYSIS_EXTRA_SEEDS.get()));
    }
}
