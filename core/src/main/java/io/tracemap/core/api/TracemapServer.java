package io.tracemap.core.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.tracemap.analyzer.discovery.ProjectDiscovery;
import io.tracemap.core.export.MermaidExporter;
import io.tracemap.core.fsbrowse.FsBrowser;
import io.tracemap.core.model.GraphModels.*;
import io.tracemap.core.rules.RulesEngine;
import io.tracemap.core.scan.ScanOrchestrator;
import io.tracemap.core.store.TracemapStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/**
 * Local-only (127.0.0.1) Javalin REST + SSE server with session token and Host/Origin checks.
 */
public class TracemapServer {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TracemapStore store;
    private final ScanOrchestrator orchestrator;
    private final FsBrowser fsBrowser = new FsBrowser();
    private final RulesEngine rulesEngine = new RulesEngine();
    private final String sessionToken;
    private Javalin app;

    public TracemapServer(TracemapStore store, Path builtinRulesDir, String fixedToken) {
        this.store = store;
        this.orchestrator = new ScanOrchestrator(store, builtinRulesDir);
        this.sessionToken = fixedToken != null ? fixedToken : generateToken();
    }

    public String getSessionToken() {
        return sessionToken;
    }

    public int start(int port) {
        this.app = Javalin.create(config -> {
            if (TracemapServer.class.getResource("/static/index.html") != null) {
                config.staticFiles.add(sf -> {
                    sf.directory = "/static";
                    sf.hostedPath = "/";
                });
                config.spaRoot.addFile("/", "/static/index.html");
            }
            config.bundledPlugins.enableCors(cors -> cors.addRule(it -> {
                it.reflectClientOrigin = true;
            }));
        });

        // Security middleware on all routes for Host/Origin, and token on /api/*
        app.before("/*", ctx -> {
            String host = ctx.host();
            if (host != null && !host.startsWith("127.0.0.1") && !host.startsWith("localhost")) {
                ctx.status(HttpStatus.FORBIDDEN).result("Invalid Host");
                return;
            }
            String origin = ctx.header("Origin");
            if (origin != null && !origin.startsWith("http://127.0.0.1") && !origin.startsWith("http://localhost")) {
                ctx.status(HttpStatus.FORBIDDEN).result("Invalid Origin");
            }
        });
        app.before("/api/*", this::enforceSecurity);

        // FS Browser
        app.get("/api/fs/roots", ctx -> ctx.json(fsBrowser.getRoots()));
        app.get("/api/fs/list", ctx -> {
            String path = ctx.queryParam("path");
            ctx.json(fsBrowser.listDirectories(path));
        });

        // Repos
        app.post("/api/repos", this::registerRepo);
        app.get("/api/repos", ctx -> ctx.json(store.listRepos()));
        app.delete("/api/repos/{id}", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            boolean ok = store.deleteRepo(id);
            if (!ok) ctx.status(HttpStatus.NOT_FOUND);
            else ctx.json(Map.of("deleted", true));
        });

        // Scans
        app.post("/api/repos/{id}/scan", ctx -> {
            long repoId = Long.parseLong(ctx.pathParam("id"));
            Map<?, ?> body = ctx.body().isBlank() ? Map.of() : MAPPER.readValue(ctx.body(), Map.class);
            boolean full = "full".equalsIgnoreCase(String.valueOf(body.get("mode")));
            long scanId = orchestrator.startScan(repoId, full);
            ctx.status(HttpStatus.ACCEPTED).json(Map.of("scanId", scanId));
        });

        app.get("/api/scans/{id}", ctx -> {
            long scanId = Long.parseLong(ctx.pathParam("id"));
            ScanOrchestrator.ScanState st = orchestrator.getScanState(scanId);
            if (st != null && "running".equals(st.status)) {
                ctx.json(st.toDto());
                return;
            }
            ScanInfo info = store.getScan(scanId);
            if (info == null) ctx.status(HttpStatus.NOT_FOUND);
            else ctx.json(info);
        });

        app.post("/api/scans/{id}/cancel", ctx -> {
            long scanId = Long.parseLong(ctx.pathParam("id"));
            ctx.json(Map.of("cancelled", orchestrator.cancelScan(scanId)));
        });

        app.sse("/api/scans/{id}/events", client -> {
            long scanId = Long.parseLong(client.ctx().pathParam("id"));
            ScanOrchestrator.ScanState st = orchestrator.getScanState(scanId);
            if (st == null) {
                try {
                    ScanInfo dbScan = store.getScan(scanId);
                    if (dbScan != null) {
                        client.sendEvent("progress", MAPPER.writeValueAsString(dbScan));
                    }
                } catch (Exception ignored) {}
                client.close();
                return;
            }
            try {
                client.sendEvent("progress", MAPPER.writeValueAsString(st.toDto()));
            } catch (Exception ignored) {}
            if (!"running".equals(st.status)) {
                client.close();
                return;
            }
            CountDownLatch doneLatch = new CountDownLatch(1);
            var listener = (java.util.function.Consumer<ScanInfo>) info -> {
                try {
                    client.sendEvent("progress", MAPPER.writeValueAsString(info));
                    if (!"running".equals(info.status)) {
                        doneLatch.countDown();
                    }
                } catch (Exception e) {
                    doneLatch.countDown();
                }
            };
            st.listeners.add(listener);
            client.onClose(doneLatch::countDown);
            try {
                doneLatch.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                st.listeners.remove(listener);
            }
        });

        // Nodes & Lineage
        app.get("/api/repos/{id}/nodes", ctx -> {
            long repoId = Long.parseLong(ctx.pathParam("id"));
            String kind = ctx.queryParam("kind");
            String q = ctx.queryParam("q");
            int limit = ctx.queryParamAsClass("limit", Integer.class).getOrDefault(200);
            int offset = ctx.queryParamAsClass("offset", Integer.class).getOrDefault(0);
            ctx.json(store.queryNodes(repoId, kind, q, limit, offset));
        });

        app.get("/api/nodes/{id}", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            NodeDto node = store.getNode(id);
            if (node == null) ctx.status(HttpStatus.NOT_FOUND);
            else ctx.json(node);
        });

        app.get("/api/nodes/{id}/lineage", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            String dir = ctx.queryParamAsClass("dir", String.class).getOrDefault("down");
            int depth = ctx.queryParamAsClass("depth", Integer.class).getOrDefault(3);
            String kindsParam = ctx.queryParam("kinds");
            Set<String> kinds = new HashSet<>();
            if (kindsParam != null && !kindsParam.isBlank()) {
                for (String k : kindsParam.split(",")) {
                    if (!k.isBlank()) kinds.add(k.trim().toUpperCase(Locale.ROOT));
                }
            }
            String minConf = ctx.queryParamAsClass("minConfidence", String.class).getOrDefault("unresolved");
            ctx.json(store.getLineage(id, dir, depth, kinds, minConf));
        });

        app.get("/api/nodes/{id}/paths", ctx -> {
            long fromId = Long.parseLong(ctx.pathParam("id"));
            long toId = ctx.queryParamAsClass("to", Long.class).get();
            ctx.json(store.findShortestPaths(fromId, toId, 8));
        });

        app.get("/api/nodes/{id}/source", ctx -> {
            long id = Long.parseLong(ctx.pathParam("id"));
            int context = ctx.queryParamAsClass("context", Integer.class).getOrDefault(15);
            NodeDto node = store.getNode(id);
            if (node == null || node.repoId == null || node.filePath == null) {
                ctx.status(HttpStatus.NOT_FOUND).json(Map.of("error", "Source location not available"));
                return;
            }
            RepoInfo repo = store.getRepo(node.repoId);
            if (repo == null) {
                ctx.status(HttpStatus.NOT_FOUND);
                return;
            }
            int line = node.line != null ? node.line : 1;
            ctx.json(fsBrowser.readSourceSnippet(Path.of(repo.path), node.filePath, line, context));
        });

        // Coverage
        app.get("/api/repos/{id}/coverage", ctx -> {
            long repoId = Long.parseLong(ctx.pathParam("id"));
            ctx.json(store.getCoverageReport(repoId));
        });

        // Rules / Env / Services YAML config files in <repo>/.tracemap/
        app.get("/api/repos/{id}/rules", ctx -> readRepoYaml(ctx, "rules/custom.yml"));
        app.put("/api/repos/{id}/rules", ctx -> writeRepoYaml(ctx, "rules/custom.yml"));
        app.post("/api/repos/{id}/rules/validate", ctx -> {
            Map<?, ?> body = MAPPER.readValue(ctx.body(), Map.class);
            String yaml = String.valueOf(body.get("yaml"));
            List<String> errors = rulesEngine.validateYaml(yaml);
            ctx.json(Map.of("valid", errors.isEmpty(), "errors", errors));
        });

        app.get("/api/repos/{id}/env", ctx -> readRepoYaml(ctx, "env.yml"));
        app.put("/api/repos/{id}/env", ctx -> writeRepoYaml(ctx, "env.yml"));
        app.get("/api/repos/{id}/services", ctx -> readRepoYaml(ctx, "services.yml"));
        app.put("/api/repos/{id}/services", ctx -> writeRepoYaml(ctx, "services.yml"));

        // Export
        app.post("/api/export", ctx -> {
            Map<?, ?> body = MAPPER.readValue(ctx.body(), Map.class);
            long nodeId = ((Number) body.get("nodeId")).longValue();
            String format = String.valueOf(body.get("format"));
            String dir = body.get("dir") != null ? String.valueOf(body.get("dir")) : "down";
            int depth = body.get("depth") instanceof Number n ? n.intValue() : 3;
            LineageResponse lineage = store.getLineage(nodeId, dir, depth, Set.of(), "unresolved");
            if ("mermaid".equalsIgnoreCase(format)) {
                ctx.contentType("text/plain; charset=utf-8").result(new MermaidExporter().toMermaid(lineage));
            } else {
                ctx.json(lineage);
            }
        });

        app.exception(SecurityException.class, (e, ctx) -> ctx.status(HttpStatus.FORBIDDEN).json(Map.of("error", e.getMessage())));
        app.exception(IllegalArgumentException.class, (e, ctx) -> ctx.status(HttpStatus.BAD_REQUEST).json(Map.of("error", e.getMessage())));

        app.start("127.0.0.1", port);
        return app.port();
    }

    public void stop() {
        if (app != null) app.stop();
    }

    private void enforceSecurity(Context ctx) {
        if ("OPTIONS".equalsIgnoreCase(ctx.method().name())) return;

        // Host header check
        String host = ctx.host();
        if (host != null && !host.startsWith("127.0.0.1") && !host.startsWith("localhost")) {
            ctx.status(HttpStatus.FORBIDDEN).result("Invalid Host");
            return;
        }
        // Origin check if present
        String origin = ctx.header("Origin");
        if (origin != null && !origin.startsWith("http://127.0.0.1") && !origin.startsWith("http://localhost")) {
            ctx.status(HttpStatus.FORBIDDEN).result("Invalid Origin");
            return;
        }
        // Token check
        String token = ctx.header("X-Tracemap-Token");
        if (token == null) token = ctx.queryParam("token");
        if (!sessionToken.equals(token)) {
            ctx.status(HttpStatus.UNAUTHORIZED).json(Map.of("error", "Missing or invalid Tracemap session token"));
        }
    }

    private void registerRepo(Context ctx) throws Exception {
        Map<?, ?> body = MAPPER.readValue(ctx.body(), Map.class);
        String rawPath = body.get("path") != null ? String.valueOf(body.get("path")) : null;
        if (rawPath == null || rawPath.isBlank()) {
            ctx.status(HttpStatus.BAD_REQUEST).json(Map.of("error", "path is required"));
            return;
        }
        Path p = Path.of(rawPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(p)) {
            ctx.status(HttpStatus.BAD_REQUEST).json(Map.of("error", "Directory does not exist: " + p));
            return;
        }
        var discovery = new ProjectDiscovery().discover(p);
        String name = body.get("name") != null ? String.valueOf(body.get("name")) : discovery.name;
        RepoInfo info = store.upsertRepo(name, discovery.serviceName, p.toString(), discovery.vcsCommit, discovery.stack);
        ctx.status(HttpStatus.CREATED).json(info);
    }

    private void readRepoYaml(Context ctx, String relPath) throws Exception {
        long repoId = Long.parseLong(ctx.pathParam("id"));
        RepoInfo repo = store.getRepo(repoId);
        if (repo == null) { ctx.status(HttpStatus.NOT_FOUND); return; }
        Path target = Path.of(repo.path, ".tracemap", relPath);
        String content = Files.isRegularFile(target) ? Files.readString(target, StandardCharsets.UTF_8) : "";
        ctx.json(Map.of("yaml", content));
    }

    private void writeRepoYaml(Context ctx, String relPath) throws Exception {
        long repoId = Long.parseLong(ctx.pathParam("id"));
        RepoInfo repo = store.getRepo(repoId);
        if (repo == null) { ctx.status(HttpStatus.NOT_FOUND); return; }
        Map<?, ?> body = MAPPER.readValue(ctx.body(), Map.class);
        String yaml = body.get("yaml") != null ? String.valueOf(body.get("yaml")) : "";
        Path target = Path.of(repo.path, ".tracemap", relPath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, yaml, StandardCharsets.UTF_8);
        ctx.json(Map.of("saved", true));
    }

    private static String generateToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
