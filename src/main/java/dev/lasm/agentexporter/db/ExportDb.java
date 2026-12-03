package dev.lasm.agentexporter.db;

import dev.lasm.agentexporter.analysis.Analysis;
import dev.lasm.agentexporter.export.ExportSession;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;

/** Writes an {@link ExportSession} into a fresh SQLite file and runs the analysis on it. */
public final class ExportDb {
    /** Opens a database file. Uses the driver directly: DriverManager may not see jar-in-jar classes in production. */
    public static Connection open(Path file) throws SQLException {
        Connection c = new org.sqlite.JDBC().connect("jdbc:sqlite:" + file.toAbsolutePath(), new Properties());
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode=OFF");
            s.execute("PRAGMA synchronous=OFF");
            s.execute("PRAGMA temp_store=MEMORY");
        }
        return c;
    }

    /**
     * Writes the session to {@code out} (via a temp file and an atomic move), runs the analysis and writes the README
     * next to it.
     */
    public static void write(ExportSession session, Path out, Analysis.Options options, Consumer<String> progress)
            throws SQLException, IOException {
        Files.createDirectories(out.getParent());
        Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        try (Connection c = open(tmp)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                for (Schema.Table t : Schema.TABLES.values()) s.execute(t.ddl());
            }
            for (Map.Entry<String, List<Object[]>> e : session.rows().entrySet()) {
                progress.accept("writing " + e.getKey() + " (" + e.getValue().size() + " rows)");
                insertAll(c, Schema.get(e.getKey()), e.getValue());
            }
            writeDocs(c);
            c.commit();
            try (Statement s = c.createStatement()) {
                for (Schema.Table t : Schema.TABLES.values()) for (String ix : t.indexes()) s.execute(ix);
                for (Schema.View v : Schema.VIEWS) s.execute("CREATE VIEW " + v.name() + " AS " + v.sql());
            }
            c.commit();
            progress.accept("analyzing");
            Analysis.run(c, options, progress);
            c.commit();
            try (Statement s = c.createStatement()) {
                s.execute("ANALYZE");
            }
            c.commit();
        }
        Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        Files.writeString(out.resolveSibling("README.md"), Readme.render(out.getFileName().toString()));
    }

    /** Re-runs only the analysis on an existing export database. */
    public static void reanalyze(Path db, Analysis.Options options, Consumer<String> progress) throws SQLException {
        try (Connection c = open(db)) {
            c.setAutoCommit(false);
            Analysis.run(c, options, progress);
            c.commit();
        }
    }

    static void insertAll(Connection c, Schema.Table t, List<Object[]> rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(t.insertSql())) {
            int n = 0;
            for (Object[] row : rows) {
                for (int i = 0; i < row.length; i++) ps.setObject(i + 1, row[i]);
                ps.addBatch();
                if (++n % 5000 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }

    private static void writeDocs(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO _doc VALUES (?,?,?)")) {
            for (Schema.Table t : Schema.TABLES.values()) {
                add(ps, t.name(), "", t.doc());
                for (Schema.Column col : t.columns()) add(ps, t.name(), col.name(), col.doc());
            }
            for (Schema.View v : Schema.VIEWS) add(ps, v.name(), "", "VIEW: " + v.doc());
            ps.executeBatch();
        }
    }

    private static void add(PreparedStatement ps, String a, String b, String text) throws SQLException {
        ps.setString(1, a);
        ps.setString(2, b);
        ps.setString(3, text);
        ps.addBatch();
    }

    private ExportDb() {}
}
