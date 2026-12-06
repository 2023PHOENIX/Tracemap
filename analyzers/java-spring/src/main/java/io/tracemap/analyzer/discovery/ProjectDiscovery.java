package io.tracemap.analyzer.discovery;

import org.yaml.snakeyaml.Yaml;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Stage 0: Read-only project discovery for Java/Spring Boot repositories.
 * Finds modules, source roots, resource roots, config files, and optional .m2 jars without executing builds.
 */
public class ProjectDiscovery {

    public static class DiscoveryResult {
        public Path repoRoot;
        public String name;
        public String serviceName;
        public String vcsCommit;
        public String buildTool = "unknown"; // maven | gradle | unknown
        public List<Path> sourceRoots = new ArrayList<>();
        public List<Path> resourceRoots = new ArrayList<>();
        public List<Path> javaFiles = new ArrayList<>();
        public List<Path> xmlFiles = new ArrayList<>();
        public List<Path> configFiles = new ArrayList<>();
        public List<Path> classpathJars = new ArrayList<>();
        public Map<String, Object> stack = new LinkedHashMap<>();
    }

    public DiscoveryResult discover(Path repoRoot) throws IOException {
        DiscoveryResult res = new DiscoveryResult();
        res.repoRoot = repoRoot.toAbsolutePath().normalize();
        res.name = res.repoRoot.getFileName() != null ? res.repoRoot.getFileName().toString() : res.repoRoot.toString();
        res.vcsCommit = readGitHead(res.repoRoot);

        boolean hasPom = Files.exists(res.repoRoot.resolve("pom.xml"));
        boolean hasGradle = Files.exists(res.repoRoot.resolve("build.gradle"))
            || Files.exists(res.repoRoot.resolve("build.gradle.kts"));

        if (hasPom) res.buildTool = "maven";
        else if (hasGradle) res.buildTool = "gradle";

        List<Path> moduleDirs = new ArrayList<>();
        moduleDirs.add(res.repoRoot);
        if (hasPom) {
            discoverMavenModules(res.repoRoot, moduleDirs);
        }

        Set<Path> seenSrc = new LinkedHashSet<>();
        Set<Path> seenRes = new LinkedHashSet<>();
        for (Path mod : moduleDirs) {
            addIfDir(mod.resolve("src/main/java"), seenSrc);
            addIfDir(mod.resolve("target/generated-sources/openapi/src/main/java"), seenSrc);
            addIfDir(mod.resolve("target/generated-sources/annotations"), seenSrc);
            addIfDir(mod.resolve("build/generated/sources/annotationProcessor/java/main"), seenSrc);
            addIfDir(mod.resolve("src/main/resources"), seenRes);
        }
        res.sourceRoots.addAll(seenSrc);
        res.resourceRoots.addAll(seenRes);

        // Fallback: if no standard src/main/java found, scan repoRoot for .java files
        if (res.sourceRoots.isEmpty()) {
            res.sourceRoots.add(res.repoRoot);
        }

        // Index files
        for (Path srcRoot : res.sourceRoots) {
            try (var walk = Files.walk(srcRoot)) {
                walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                    .sorted()
                    .forEach(res.javaFiles::add);
            }
        }
        for (Path resRoot : res.resourceRoots) {
            try (var walk = Files.walk(resRoot)) {
                walk.filter(Files::isRegularFile).sorted().forEach(p -> {
                    String fn = p.getFileName().toString().toLowerCase();
                    if (fn.endsWith(".xml")) {
                        res.xmlFiles.add(p);
                    } else if ((fn.startsWith("application") || fn.startsWith("bootstrap"))
                        && (fn.endsWith(".yml") || fn.endsWith(".yaml") || fn.endsWith(".properties"))) {
                        res.configFiles.add(p);
                    }
                });
            }
        }

        // Check .tracemap/env.yml if present
        Path envYml = res.repoRoot.resolve(".tracemap/env.yml");
        if (Files.isRegularFile(envYml)) {
            res.configFiles.add(envYml);
        }

        // Detect service name
        res.serviceName = detectServiceName(res);
        if (res.serviceName == null || res.serviceName.isBlank()) {
            res.serviceName = res.name;
        }

        res.stack.put("lang", "java");
        res.stack.put("framework", "spring-boot");
        res.stack.put("buildTool", res.buildTool);
        res.stack.put("modules", moduleDirs.size());

        return res;
    }

    private void discoverMavenModules(Path root, List<Path> out) {
        Path pom = root.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) return;
        try (InputStream is = Files.newInputStream(pom)) {
            var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(is);
            var nodes = doc.getElementsByTagName("module");
            for (int i = 0; i < nodes.getLength(); i++) {
                String modName = nodes.item(i).getTextContent().trim();
                if (!modName.isEmpty()) {
                    Path modDir = root.resolve(modName).normalize();
                    if (Files.isDirectory(modDir) && !out.contains(modDir)) {
                        out.add(modDir);
                        discoverMavenModules(modDir, out);
                    }
                }
            }
        } catch (Exception ignored) {
            // Best-effort POM parsing
        }
    }

    private String detectServiceName(DiscoveryResult res) {
        Yaml yaml = new Yaml();
        for (Path cfg : res.configFiles) {
            String fn = cfg.getFileName().toString().toLowerCase();
            if (fn.equals("application.yml") || fn.equals("application.yaml") || fn.equals("bootstrap.yml")) {
                try {
                    Object obj = yaml.load(Files.readString(cfg, StandardCharsets.UTF_8));
                    if (obj instanceof Map<?, ?> m && m.get("spring") instanceof Map<?, ?> sp
                        && sp.get("application") instanceof Map<?, ?> app && app.get("name") != null) {
                        return String.valueOf(app.get("name"));
                    }
                } catch (Exception ignored) {}
            } else if (fn.equals("application.properties") || fn.equals("bootstrap.properties")) {
                try {
                    Properties props = new Properties();
                    try (var r = Files.newBufferedReader(cfg, StandardCharsets.UTF_8)) {
                        props.load(r);
                    }
                    String name = props.getProperty("spring.application.name");
                    if (name != null && !name.isBlank()) return name.trim();
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private String readGitHead(Path repoRoot) {
        Path head = repoRoot.resolve(".git/HEAD");
        if (!Files.isRegularFile(head)) return null;
        try {
            String content = Files.readString(head, StandardCharsets.UTF_8).trim();
            if (content.startsWith("ref: ")) {
                Path refPath = repoRoot.resolve(".git").resolve(content.substring(5).trim());
                if (Files.isRegularFile(refPath)) {
                    return Files.readString(refPath, StandardCharsets.UTF_8).trim();
                }
            }
            return content;
        } catch (Exception e) {
            return null;
        }
    }

    private static void addIfDir(Path p, Set<Path> set) {
        if (Files.isDirectory(p)) {
            set.add(p.toAbsolutePath().normalize());
        }
    }
}
