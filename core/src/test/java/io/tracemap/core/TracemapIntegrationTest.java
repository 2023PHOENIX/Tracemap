package io.tracemap.core;

import io.tracemap.analyzer.discovery.ProjectDiscovery;
import io.tracemap.core.export.MermaidExporter;
import io.tracemap.core.model.GraphModels.*;
import io.tracemap.core.scan.ScanOrchestrator;
import io.tracemap.core.store.TracemapStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TracemapIntegrationTest {

    private static Path fixturesDir() {
        Path p = Path.of("fixtures").toAbsolutePath().normalize();
        if (p.toFile().isDirectory()) return p;
        return Path.of("..", "fixtures").toAbsolutePath().normalize();
    }

    private static Path builtinRulesDir() {
        Path p = Path.of("rules", "builtin").toAbsolutePath().normalize();
        if (p.toFile().isDirectory()) return p;
        return Path.of("..", "rules", "builtin").toAbsolutePath().normalize();
    }

    @Test
    void testSpringBasicScanAndIncremental(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("tracemap.db");
        Path repoPath = fixturesDir().resolve("spring-basic");

        try (TracemapStore store = new TracemapStore(dbPath)) {
            var disc = new ProjectDiscovery().discover(repoPath);
            RepoInfo repo = store.upsertRepo(disc.name, disc.serviceName, repoPath.toString(), disc.vcsCommit, disc.stack);

            ScanOrchestrator orch = new ScanOrchestrator(store, builtinRulesDir());
            ScanInfo scan1 = orch.runScanSync(repo.id, false);
            assertEquals("done", scan1.status);
            assertTrue(((Number) scan1.stats.get("filesParsed")).intValue() > 0);

            List<NodeDto> endpoints = store.queryNodes(repo.id, "ENDPOINT", null, 50, 0);
            assertEquals(1, endpoints.size());
            assertEquals("GET /api/v1/recommendation", endpoints.get(0).name);

            LineageResponse lineage = store.getLineage(endpoints.get(0).id, "down", 4, Set.of(), "unresolved");
            assertTrue(lineage.nodes.stream().anyMatch(n -> "TABLE".equals(n.kind) && "pricing_rules".equals(n.name)));
            assertTrue(lineage.nodes.stream().anyMatch(n -> "TOPIC".equals(n.kind) && "pricing.recommended".equals(n.name)));
            assertTrue(lineage.nodes.stream().anyMatch(n -> "EXTERNAL_ENDPOINT".equals(n.kind)
                && n.name.contains("/customers/")));

            // FTS5 search
            List<NodeDto> searched = store.queryNodes(repo.id, "ENDPOINT", "recommend", 10, 0);
            assertEquals(1, searched.size());

            // Mermaid export
            String mermaid = new MermaidExporter().toMermaid(lineage);
            assertTrue(mermaid.startsWith("flowchart LR"));
            assertTrue(mermaid.contains("pricing_rules"));

            // Incremental re-scan with no changes
            ScanInfo scan2 = orch.runScanSync(repo.id, false);
            assertEquals("done", scan2.status);
            assertEquals(0, ((Number) scan2.stats.get("filesParsed")).intValue());
        }
    }

    @Test
    void testSpringEnterpriseMetaAnnotationsMyBatisAndUnresolved(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("tracemap.db");
        Path repoPath = fixturesDir().resolve("spring-enterprise");

        try (TracemapStore store = new TracemapStore(dbPath)) {
            var disc = new ProjectDiscovery().discover(repoPath);
            RepoInfo repo = store.upsertRepo(disc.name, disc.serviceName, repoPath.toString(), disc.vcsCommit, disc.stack);

            ScanOrchestrator orch = new ScanOrchestrator(store, builtinRulesDir());
            ScanInfo scan = orch.runScanSync(repo.id, false);
            assertEquals("done", scan.status);

            List<NodeDto> endpoints = store.queryNodes(repo.id, "ENDPOINT", null, 50, 0);
            assertTrue(endpoints.stream().anyMatch(e -> "POST /v2/quote".equals(e.name)),
                "Expected meta-annotated @AcmeApi POST /v2/quote");

            List<NodeDto> jobs = store.queryNodes(repo.id, "JOB", null, 50, 0);
            assertEquals(1, jobs.size());
            assertTrue(jobs.get(0).name.contains("refreshQuotes"));

            List<NodeDto> listeners = store.queryNodes(repo.id, "LISTENER", null, 50, 0);
            assertEquals(1, listeners.size());
            assertTrue(listeners.get(0).name.contains("quote.requested"));

            LineageResponse lineage = store.getLineage(endpoints.get(0).id, "down", 4, Set.of(), "unresolved");
            assertTrue(lineage.nodes.stream().anyMatch(n -> "TABLE".equals(n.kind) && "quote_history".equals(n.name)));
            assertTrue(lineage.nodes.stream().anyMatch(n -> "TABLE".equals(n.kind) && "pricing_rules".equals(n.name)));
            assertTrue(lineage.nodes.stream().anyMatch(n -> "TABLE".equals(n.kind) && "group_policy".equals(n.name)));
            assertTrue(lineage.nodes.stream().anyMatch(n -> "EXTERNAL_ENDPOINT".equals(n.kind)
                && n.name.contains("https://partner.internal.acme.com/api/v1/rates")));

            CoverageReport cov = store.getCoverageReport(repo.id);
            assertTrue(cov.unresolvedCount >= 2, "Expected AcmeClient + Class.forName in unresolved");
        }
    }

    @Test
    void testMultiRepoCrossLinkingAndReverseLineage(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("tracemap.db");
        Path multiRoot = fixturesDir().resolve("multi-repo");

        try (TracemapStore store = new TracemapStore(dbPath)) {
            ScanOrchestrator orch = new ScanOrchestrator(store, builtinRulesDir());

            RepoInfo orderRepo = registerAndScan(store, orch, multiRoot.resolve("order-service"));
            RepoInfo pricingRepo = registerAndScan(store, orch, multiRoot.resolve("pricing-service"));
            RepoInfo rulesRepo = registerAndScan(store, orch, multiRoot.resolve("rules-service"));

            List<NodeDto> orderEps = store.queryNodes(orderRepo.id, "ENDPOINT", null, 10, 0);
            assertEquals(1, orderEps.size());

            // Walk downstream from POST /orders across all 3 services!
            LineageResponse downstream = store.getLineage(orderEps.get(0).id, "down", 8, Set.of(), "unresolved");
            assertTrue(downstream.edges.stream().anyMatch(e -> "LINKS_TO".equals(e.kind)),
                "Expected cross-repo LINKS_TO edges");
            assertTrue(downstream.nodes.stream().anyMatch(n -> "TABLE".equals(n.kind) && "price_catalog".equals(n.name)));
            assertTrue(downstream.nodes.stream().anyMatch(n -> "TABLE".equals(n.kind) && "pricing_rules".equals(n.name)));
            assertTrue(downstream.nodes.stream().anyMatch(n -> "TOPIC".equals(n.kind) && "rules.evaluated".equals(n.name)));

            // Reverse lineage on pricing_rules table
            List<NodeDto> tables = store.queryNodes(rulesRepo.id, "TABLE", "pricing_rules", 10, 0);
            assertFalse(tables.isEmpty());
            LineageResponse upstream = store.getLineage(tables.get(0).id, "up", 8, Set.of(), "unresolved");
            assertTrue(upstream.nodes.stream().anyMatch(n -> "ENDPOINT".equals(n.kind) && "POST /orders".equals(n.name)),
                "Expected reverse lineage from pricing_rules back to POST /orders");
        }
    }

    private RepoInfo registerAndScan(TracemapStore store, ScanOrchestrator orch, Path repoPath) throws Exception {
        var disc = new ProjectDiscovery().discover(repoPath);
        RepoInfo repo = store.upsertRepo(disc.name, disc.serviceName, repoPath.toString(), disc.vcsCommit, disc.stack);
        ScanInfo scan = orch.runScanSync(repo.id, false);
        assertEquals("done", scan.status);
        return repo;
    }
}
