package io.tracemap.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.tracemap.analyzer.discovery.ProjectDiscovery;
import io.tracemap.core.api.TracemapServer;
import io.tracemap.core.export.MermaidExporter;
import io.tracemap.core.model.GraphModels.LineageResponse;
import io.tracemap.core.model.GraphModels.RepoInfo;
import io.tracemap.core.model.GraphModels.ScanInfo;
import io.tracemap.core.rules.RulesEngine;
import io.tracemap.core.scan.ScanOrchestrator;
import io.tracemap.core.store.TracemapStore;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * CLI entry point for Tracemap: serve | scan | rules | export.
 */
public class TracemapMain {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "serve";
        Path dbPath = defaultDbPath();
        Path builtinRules = findBuiltinRulesDir();

        switch (cmd) {
            case "serve" -> {
                int port = 0;
                boolean openBrowser = true;
                String fixedToken = null;
                for (int i = 1; i < args.length; i++) {
                    if ("--port".equals(args[i]) && i + 1 < args.length) port = Integer.parseInt(args[++i]);
                    else if ("--db".equals(args[i]) && i + 1 < args.length) dbPath = Path.of(args[++i]);
                    else if ("--token".equals(args[i]) && i + 1 < args.length) fixedToken = args[++i];
                    else if ("--no-open".equals(args[i])) openBrowser = false;
                }
                TracemapStore store = new TracemapStore(dbPath);
                TracemapServer server = new TracemapServer(store, builtinRules, fixedToken);
                int actualPort = server.start(port);
                String url = "http://127.0.0.1:" + actualPort + "/?token=" + server.getSessionToken();
                System.out.println("Tracemap running at: " + url);
                System.out.println("Database: " + dbPath.toAbsolutePath());
                if (openBrowser && Desktop.isDesktopSupported()) {
                    try {
                        Desktop.getDesktop().browse(URI.create(url));
                    } catch (Exception ignored) {}
                }
                Thread.currentThread().join();
            }
            case "scan" -> {
                if (args.length < 2) {
                    System.err.println("Usage: tracemap scan <repo-path> [--full] [--db <path>]");
                    System.exit(1);
                }
                Path repoPath = Path.of(args[1]).toAbsolutePath().normalize();
                boolean full = false;
                for (int i = 2; i < args.length; i++) {
                    if ("--full".equals(args[i])) full = true;
                    else if ("--db".equals(args[i]) && i + 1 < args.length) dbPath = Path.of(args[++i]);
                }
                try (TracemapStore store = new TracemapStore(dbPath)) {
                    var discovery = new ProjectDiscovery().discover(repoPath);
                    RepoInfo repo = store.upsertRepo(discovery.name, discovery.serviceName,
                        repoPath.toString(), discovery.vcsCommit, discovery.stack);
                    ScanOrchestrator orch = new ScanOrchestrator(store, builtinRules);
                    ScanInfo result = orch.runScanSync(repo.id, full);
                    System.out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result));
                }
            }
            case "rules" -> {
                if (args.length >= 3 && "validate".equals(args[1])) {
                    Path repoPath = Path.of(args[2]).toAbsolutePath().normalize();
                    var rules = new RulesEngine().loadRules(repoPath, builtinRules);
                    System.out.println("Loaded rules successfully. Hash: " + rules.rulesHash);
                    System.out.printf("HTTP rules: %d, Messaging: %d, SQL: %d, Entrypoints: %d, Ignore: %d, Overrides: %d%n",
                        rules.httpClients.size(), rules.messaging.size(), rules.sql.size(),
                        rules.entrypoints.size(), rules.ignore.size(), rules.overrides.size());
                } else {
                    System.err.println("Usage: tracemap rules validate <repo-path>");
                    System.exit(1);
                }
            }
            case "export" -> {
                if (args.length < 2) {
                    System.err.println("Usage: tracemap export <node-id> [--format mermaid|json] [--db <path>]");
                    System.exit(1);
                }
                long nodeId = Long.parseLong(args[1]);
                String format = "mermaid";
                for (int i = 2; i < args.length; i++) {
                    if ("--format".equals(args[i]) && i + 1 < args.length) format = args[++i];
                    else if ("--db".equals(args[i]) && i + 1 < args.length) dbPath = Path.of(args[++i]);
                }
                try (TracemapStore store = new TracemapStore(dbPath)) {
                    LineageResponse lineage = store.getLineage(nodeId, "down", 3, Set.of(), "unresolved");
                    if ("json".equalsIgnoreCase(format)) {
                        System.out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(lineage));
                    } else {
                        System.out.println(new MermaidExporter().toMermaid(lineage));
                    }
                }
            }
            default -> {
                System.err.println("Unknown command: " + cmd);
                System.err.println("Commands: serve | scan | rules validate | export");
                System.exit(1);
            }
        }
    }

    private static Path defaultDbPath() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".tracemap", "tracemap.db");
    }

    private static Path findBuiltinRulesDir() {
        Path local = Path.of("rules", "builtin");
        if (Files.isDirectory(local)) return local;
        Path parent = Path.of("..", "rules", "builtin");
        if (Files.isDirectory(parent)) return parent;
        return null;
    }
}
