package io.tracemap.core.scan;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.tracemap.analyzer.JavaSpringAnalyzer;
import io.tracemap.analyzer.discovery.ProjectDiscovery;
import io.tracemap.analyzer.model.FactModels.FileFacts;
import io.tracemap.core.graph.CrossRepoLinker;
import io.tracemap.core.graph.GraphBuilder;
import io.tracemap.core.model.GraphModels.RepoInfo;
import io.tracemap.core.model.GraphModels.ScanInfo;
import io.tracemap.core.rules.RuleSet;
import io.tracemap.core.rules.RulesEngine;
import io.tracemap.core.store.TracemapStore;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Coordinates incremental/full repository scans, Phase A + Phase B execution, cross-repo linking, and SSE progress.
 */
public class ScanOrchestrator {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TracemapStore store;
    private final Path builtinRulesDir;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tracemap-scanner");
        t.setDaemon(true);
        return t;
    });

    private final Map<Long, ScanState> activeScans = new ConcurrentHashMap<>();

    public static class ScanState {
        public final long scanId;
        public final long repoId;
        public final AtomicBoolean cancelled = new AtomicBoolean(false);
        public volatile String status = "running";
        public volatile String phase = "starting";
        public volatile int progress = 0;
        public volatile String message = "Starting scan...";
        public final List<Consumer<ScanInfo>> listeners = new CopyOnWriteArrayList<>();

        public ScanState(long scanId, long repoId) {
            this.scanId = scanId;
            this.repoId = repoId;
        }

        public ScanInfo toDto() {
            ScanInfo info = new ScanInfo();
            info.id = scanId;
            info.repoId = repoId;
            info.status = status;
            info.phase = phase;
            info.progress = progress;
            info.message = message;
            return info;
        }
    }

    public ScanOrchestrator(TracemapStore store, Path builtinRulesDir) {
        this.store = store;
        this.builtinRulesDir = builtinRulesDir;
    }

    public long startScan(long repoId, boolean full) throws Exception {
        RepoInfo repo = store.getRepo(repoId);
        if (repo == null) throw new IllegalArgumentException("Repo not found: " + repoId);

        RulesEngine rulesEngine = new RulesEngine();
        RuleSet rules = rulesEngine.loadRules(Path.of(repo.path), builtinRulesDir);
        long scanId = store.createScan(repoId, JavaSpringAnalyzer.ANALYZER_VERSION, rules.rulesHash);

        ScanState state = new ScanState(scanId, repoId);
        activeScans.put(scanId, state);

        executor.submit(() -> runScan(repo, rules, full, state));
        return scanId;
    }

    public ScanInfo runScanSync(long repoId, boolean full) throws Exception {
        RepoInfo repo = store.getRepo(repoId);
        if (repo == null) throw new IllegalArgumentException("Repo not found: " + repoId);

        RulesEngine rulesEngine = new RulesEngine();
        RuleSet rules = rulesEngine.loadRules(Path.of(repo.path), builtinRulesDir);
        long scanId = store.createScan(repoId, JavaSpringAnalyzer.ANALYZER_VERSION, rules.rulesHash);

        ScanState state = new ScanState(scanId, repoId);
        activeScans.put(scanId, state);
        runScan(repo, rules, full, state);
        return store.getScan(scanId);
    }

    public ScanState getScanState(long scanId) {
        return activeScans.get(scanId);
    }

    public boolean cancelScan(long scanId) {
        ScanState state = activeScans.get(scanId);
        if (state != null) {
            state.cancelled.set(true);
            return true;
        }
        return false;
    }

    private void runScan(RepoInfo repo, RuleSet rules, boolean full, ScanState state) {
        long t0 = System.currentTimeMillis();
        try {
            Path repoRoot = Path.of(repo.path);
            JavaSpringAnalyzer analyzer = new JavaSpringAnalyzer();

            emit(state, "discover", 10, "Discovering project modules and source roots...");
            ProjectDiscovery.DiscoveryResult discovery = analyzer.discover(repoRoot);
            if (repo.serviceName == null || repo.serviceName.isBlank()) {
                store.updateRepoServiceName(repo.id, discovery.serviceName);
                repo.serviceName = discovery.serviceName;
            }
            if (checkCancelled(state)) return;

            emit(state, "index", 25, "Indexing and hashing source files...");
            List<JavaSpringAnalyzer.FileHashEntry> indexed = analyzer.indexFiles(discovery);
            Map<String, TracemapStore.CachedFile> cached = store.getFilesByRepo(repo.id);

            boolean forceReparse = full;
            if (!forceReparse && repo.lastScanId != null) {
                ScanInfo prev = store.getScan(repo.lastScanId);
                if (prev == null || !JavaSpringAnalyzer.ANALYZER_VERSION.equals(prev.analyzerVer)) {
                    forceReparse = true;
                }
            }

            List<JavaSpringAnalyzer.FileHashEntry> toParse = new ArrayList<>();
            List<GraphBuilder.FileWithId> allFiles = new ArrayList<>();
            Set<String> activePaths = new HashSet<>();

            for (var entry : indexed) {
                activePaths.add(entry.relPath());
                TracemapStore.CachedFile cf = cached.get(entry.relPath());
                if (!forceReparse && cf != null && entry.sha256().equals(cf.sha256()) && cf.factsJson() != null) {
                    FileFacts ff = MAPPER.readValue(cf.factsJson(), FileFacts.class);
                    allFiles.add(new GraphBuilder.FileWithId(cf.id(), ff));
                } else {
                    toParse.add(entry);
                }
            }
            store.deleteMissingFiles(repo.id, activePaths);
            if (checkCancelled(state)) return;

            emit(state, "parse", 50,
                String.format("Parsing %d changed files (%d cached)...", toParse.size(), allFiles.size()));
            List<FileFacts> parsedFacts = analyzer.extractChangedFacts(discovery, toParse);
            for (FileFacts ff : parsedFacts) {
                byte[] jsonBytes = MAPPER.writeValueAsBytes(ff);
                long fileId = store.upsertFile(repo.id, ff.file, ff.sha256, ff.lang, ff.parseStatus, jsonBytes);
                allFiles.add(new GraphBuilder.FileWithId(fileId, ff));
            }
            if (checkCancelled(state)) return;

            emit(state, "graph", 75, "Building call graph and resolving sinks...");
            String svcName = repo.serviceName != null ? repo.serviceName : repo.name;
            Map<String, Object> stats = new GraphBuilder().buildAndPersist(store, repo.id, svcName, allFiles, rules);
            if (checkCancelled(state)) return;

            emit(state, "link", 90, "Linking cross-service endpoints...");
            int linked = new CrossRepoLinker().linkAll(store);
            stats.put("linkedCrossRepo", linked);
            stats.put("filesTotal", indexed.size());
            stats.put("filesParsed", toParse.size());
            stats.put("filesCached", indexed.size() - toParse.size());
            stats.put("durationMs", System.currentTimeMillis() - t0);

            store.finishScan(state.scanId, repo.id, "done", stats);
            state.status = "done";
            emit(state, "done", 100, "Scan complete.");
        } catch (Throwable e) {
            try {
                store.finishScan(state.scanId, repo.id, "failed", Map.of("error", String.valueOf(e.getMessage())));
            } catch (Exception ignored) {}
            state.status = "failed";
            emit(state, "failed", 100, "Scan failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private boolean checkCancelled(ScanState state) throws Exception {
        if (state.cancelled.get()) {
            store.finishScan(state.scanId, state.repoId, "cancelled", Map.of());
            state.status = "cancelled";
            emit(state, "cancelled", 100, "Scan cancelled.");
            return true;
        }
        return false;
    }

    private void emit(ScanState state, String phase, int progress, String message) {
        state.phase = phase;
        state.progress = progress;
        state.message = message;
        ScanInfo dto = state.toDto();
        for (Consumer<ScanInfo> l : state.listeners) {
            try {
                l.accept(dto);
            } catch (Exception ignored) {}
        }
    }
}
