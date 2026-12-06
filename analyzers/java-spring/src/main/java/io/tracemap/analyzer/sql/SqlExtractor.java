package io.tracemap.analyzer.sql;

import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts table names and read/write intent from SQL strings using JSqlParser with regex fallback.
 */
public class SqlExtractor {

    public record SqlResult(List<String> tables, String intent) {}

    private static final Pattern FROM_JOIN_PATTERN = Pattern.compile(
        "(?i)\\b(?:FROM|JOIN|INTO|UPDATE|DELETE\\s+FROM|MERGE\\s+INTO)\\s+([a-zA-Z0-9_.\"`]+)"
    );

    public SqlResult analyze(String sql) {
        if (sql == null || sql.isBlank()) {
            return new SqlResult(List.of(), "unknown");
        }
        String normalized = sql.replaceAll("\\$\\{[^}]+}", "1")
            .replaceAll("#\\{[^}]+}", ":p")
            .replaceAll(":[a-zA-Z0-9_]+", ":p");

        try {
            Statement stmt = CCJSqlParserUtil.parse(normalized);
            String intent = switch (stmt) {
                case Select s -> "read";
                case Insert i -> "write";
                case Update u -> "write";
                case Delete d -> "write";
                case Merge m -> "write";
                default -> "unknown";
            };
            TablesNamesFinder finder = new TablesNamesFinder();
            Set<String> tables = finder.getTables(stmt);
            List<String> clean = new ArrayList<>();
            for (String t : tables) {
                String c = cleanTableName(t);
                if (!c.isEmpty() && !clean.contains(c)) clean.add(c);
            }
            return new SqlResult(clean, intent);
        } catch (Exception e) {
            return fallbackRegex(sql);
        }
    }

    private SqlResult fallbackRegex(String sql) {
        String trimmed = sql.trim().toUpperCase(Locale.ROOT);
        String intent = "unknown";
        if (trimmed.startsWith("SELECT") || trimmed.startsWith("WITH")) intent = "read";
        else if (trimmed.startsWith("INSERT") || trimmed.startsWith("UPDATE")
            || trimmed.startsWith("DELETE") || trimmed.startsWith("MERGE")) intent = "write";

        List<String> tables = new ArrayList<>();
        Matcher m = FROM_JOIN_PATTERN.matcher(sql);
        while (m.find()) {
            String t = cleanTableName(m.group(1));
            if (!t.isEmpty() && !t.equalsIgnoreCase("SELECT") && !tables.contains(t)) {
                tables.add(t);
            }
        }
        return new SqlResult(tables, intent);
    }

    private static String cleanTableName(String raw) {
        if (raw == null) return "";
        return raw.replace("\"", "").replace("`", "").trim();
    }
}
