package io.tracemap.analyzer;

import io.tracemap.analyzer.discovery.ProjectDiscovery;
import io.tracemap.analyzer.extractors.ConfigExtractor;
import io.tracemap.analyzer.extractors.JavaFileAnalyzer;
import io.tracemap.analyzer.model.FactModels.FileFacts;
import io.tracemap.analyzer.model.FactModels.MyBatisMapperFact;
import io.tracemap.analyzer.sql.MyBatisXmlExtractor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * Phase A orchestrator for Java/Spring Boot repositories.
 * Produces deterministic per-file FileFacts, skipping unchanged files when cached SHA-256 matches.
 */
public class JavaSpringAnalyzer {
    public static final String ANALYZER_VERSION = "0.1.0";

    public record FileHashEntry(Path absPath, String relPath, String sha256, String lang) {}

    public ProjectDiscovery.DiscoveryResult discover(Path repoRoot) throws Exception {
        return new ProjectDiscovery().discover(repoRoot);
    }

    public List<FileHashEntry> indexFiles(ProjectDiscovery.DiscoveryResult discovery) throws Exception {
        List<FileHashEntry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Path p : discovery.javaFiles) {
            String rel = discovery.repoRoot.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (seen.add(rel)) entries.add(new FileHashEntry(p, rel, sha256(p), "java"));
        }
        for (Path p : discovery.xmlFiles) {
            String rel = discovery.repoRoot.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (seen.add(rel)) entries.add(new FileHashEntry(p, rel, sha256(p), "xml"));
        }
        for (Path p : discovery.configFiles) {
            String rel = discovery.repoRoot.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (seen.add(rel)) {
                String lang = rel.endsWith(".properties") ? "properties" : "yaml";
                entries.add(new FileHashEntry(p, rel, sha256(p), lang));
            }
        }
        return entries;
    }

    public List<FileFacts> extractChangedFacts(ProjectDiscovery.DiscoveryResult discovery,
                                               List<FileHashEntry> toParse) throws Exception {
        if (toParse.isEmpty()) return List.of();

        JavaFileAnalyzer javaAnalyzer = new JavaFileAnalyzer(discovery.sourceRoots);
        MyBatisXmlExtractor xmlExtractor = new MyBatisXmlExtractor();
        ConfigExtractor configExtractor = new ConfigExtractor();

        int threads = Math.min(Math.max(2, Runtime.getRuntime().availableProcessors()), 8);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<FileFacts>> futures = new ArrayList<>();
            for (FileHashEntry entry : toParse) {
                futures.add(pool.submit(() -> switch (entry.lang()) {
                    case "java" -> javaAnalyzer.analyze(entry.absPath(), entry.relPath(), entry.sha256());
                    case "xml" -> {
                        FileFacts ff = new FileFacts();
                        ff.file = entry.relPath();
                        ff.sha256 = entry.sha256();
                        ff.lang = "xml";
                        MyBatisMapperFact mapper = xmlExtractor.parse(entry.absPath());
                        if (mapper != null) ff.mybatisMappers.add(mapper);
                        yield ff;
                    }
                    default -> {
                        FileFacts ff = new FileFacts();
                        ff.file = entry.relPath();
                        ff.sha256 = entry.sha256();
                        ff.lang = entry.lang();
                        ff.configProperties.putAll(configExtractor.extract(entry.absPath()));
                        yield ff;
                    }
                }));
            }
            List<FileFacts> results = new ArrayList<>(futures.size());
            for (Future<FileFacts> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdown();
        }
    }

    public static String sha256(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] bytes = Files.readAllBytes(file);
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
