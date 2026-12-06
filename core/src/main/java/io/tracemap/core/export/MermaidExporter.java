package io.tracemap.core.export;

import io.tracemap.core.model.GraphModels.EdgeDto;
import io.tracemap.core.model.GraphModels.LineageResponse;
import io.tracemap.core.model.GraphModels.NodeDto;

import java.util.HashMap;
import java.util.Map;

/**
 * Exports lineage graphs to Mermaid flowchart LR syntax (§22.3).
 */
public class MermaidExporter {

    public String toMermaid(LineageResponse lineage) {
        StringBuilder sb = new StringBuilder("flowchart LR\n");
        Map<Long, String> idMap = new HashMap<>();
        int idx = 0;
        for (NodeDto n : lineage.nodes) {
            String alias = "N" + (idx++);
            idMap.put(n.id, alias);
            String label = sanitize(n.name);
            String shape = switch (n.kind) {
                case "TABLE" -> alias + "[(\"" + label + "\")]";
                case "TOPIC" -> alias + "{{\"" + label + "\"}}";
                default -> alias + "[\"" + label + "\"]";
            };
            sb.append("  ").append(shape).append("\n");
        }
        for (EdgeDto e : lineage.edges) {
            String src = idMap.get(e.from);
            String dst = idMap.get(e.to);
            if (src == null || dst == null) continue;
            boolean dashed = "partial".equals(e.confidence) || "unresolved".equals(e.confidence);
            String arrow = dashed ? "-.->" : "-->";
            String edgeLabel = switch (e.kind) {
                case "HTTP_CALL" -> "HTTP " + e.attrs.getOrDefault("httpMethod", "");
                case "READS" -> "READ";
                case "WRITES" -> "WRITE";
                case "PUBLISHES" -> "PUBLISH";
                case "CONSUMES" -> "CONSUME";
                case "LINKS_TO" -> "LINKS_TO";
                default -> e.kind;
            };
            sb.append("  ").append(src).append(" ").append(arrow)
                .append("|\"").append(sanitize(edgeLabel.trim())).append("\"| ")
                .append(dst).append("\n");
        }
        return sb.toString();
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace("\"", "'").replace("\n", " ");
    }
}
