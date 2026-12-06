package io.tracemap.core.graph;

import io.tracemap.core.model.GraphModels.NodeDto;
import io.tracemap.core.store.TracemapStore;
import org.yaml.snakeyaml.Yaml;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Stage 9: Cross-repo linking.
 * Matches EXTERNAL_ENDPOINT nodes to real ENDPOINT nodes across all scanned repositories.
 */
public class CrossRepoLinker {
    private static final Pattern PARAM_SEGMENT = Pattern.compile("^(\\{[^}]*}|:[a-zA-Z0-9_]+|\\$\\{[^}]+})$");

    public static class ServiceMapping {
        public String serviceName;
        public List<String> baseUrls = new ArrayList<>();
        public List<String> stripPrefixes = new ArrayList<>();
    }

    public int linkAll(TracemapStore store) throws SQLException {
        List<NodeDto> endpoints = store.listAllNodesByKind("ENDPOINT");
        List<NodeDto> externals = store.listAllNodesByKind("EXTERNAL_ENDPOINT");
        var repos = store.listRepos();

        Map<String, ServiceMapping> serviceMappings = loadServiceMappings(repos);

        // Index endpoints by normalized path + httpMethod
        record EndpointCandidate(NodeDto node, String serviceName, String httpMethod, List<String> segments) {}
        List<EndpointCandidate> candidates = new ArrayList<>();
        for (NodeDto ep : endpoints) {
            String httpMethod = str(ep.attrs.get("httpMethod"), "GET").toUpperCase(Locale.ROOT);
            String path = str(ep.attrs.get("path"), "");
            String svc = str(ep.attrs.get("serviceName"), ep.repoName);
            candidates.add(new EndpointCandidate(ep, svc, httpMethod, normalizeSegments(path)));
        }

        final int[] linkedCount = {0};
        store.writeInTransaction(writer -> {
            writer.clearCrossRepoLinks();
            for (NodeDto ext : externals) {
                String extMethod = str(ext.attrs.get("httpMethod"), "GET").toUpperCase(Locale.ROOT);
                String extUrl = str(ext.attrs.get("url"), "");
                String extService = str(ext.attrs.get("serviceHint"), null);

                ParsedUrl parsed = parseUrl(extUrl);
                if (extService == null && parsed.host() != null) {
                    extService = matchServiceByHost(parsed.host(), serviceMappings, repos);
                }

                String rawPath = parsed.path();
                if (extService != null && serviceMappings.containsKey(extService)) {
                    for (String prefix : serviceMappings.get(extService).stripPrefixes) {
                        if (rawPath.startsWith(prefix)) {
                            rawPath = rawPath.substring(prefix.length());
                            if (!rawPath.startsWith("/")) rawPath = "/" + rawPath;
                        }
                    }
                }

                List<String> extSegs = normalizeSegments(rawPath);
                if (extSegs.isEmpty()) continue;

                List<EndpointCandidate> matches = new ArrayList<>();
                for (EndpointCandidate c : candidates) {
                    if (!c.httpMethod().equalsIgnoreCase(extMethod) && !"ANY".equals(extMethod)) continue;
                    if (extService != null && c.serviceName() != null
                        && !c.serviceName().equalsIgnoreCase(extService)) {
                        continue;
                    }
                    if (segmentsMatch(extSegs, c.segments())) {
                        matches.add(c);
                    }
                }

                // Fallback: if serviceHint didn't match, try path-only match across repos
                if (matches.isEmpty() && extService == null) {
                    for (EndpointCandidate c : candidates) {
                        if (!c.httpMethod().equalsIgnoreCase(extMethod) && !"ANY".equals(extMethod)) continue;
                        if (segmentsMatch(extSegs, c.segments())) {
                            matches.add(c);
                        }
                    }
                }

                if (!matches.isEmpty()) {
                    String conf = matches.size() == 1 ? "high" : "ambiguous";
                    for (EndpointCandidate m : matches) {
                        writer.upsertEdge(ext.id, m.node().id, "LINKS_TO", conf, "static", Map.of());
                    }
                    linkedCount[0]++;
                }
            }
        });
        return linkedCount[0];
    }

    public static String normalizePath(String path) {
        return "/" + String.join("/", normalizeSegments(path));
    }

    public static List<String> normalizeSegments(String path) {
        if (path == null || path.isBlank()) return List.of();
        String clean = path.split("\\?")[0].trim();
        clean = clean.replaceAll("/+", "/");
        if (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.endsWith("/") && !clean.isEmpty()) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty()) return List.of();
        String[] parts = clean.split("/");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (PARAM_SEGMENT.matcher(p).matches()) {
                out.add("{}");
            } else {
                out.add(p.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static boolean segmentsMatch(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            String sa = a.get(i);
            String sb = b.get(i);
            if ("{}".equals(sa) || "{}".equals(sb)) continue;
            if (!sa.equals(sb)) return false;
        }
        return true;
    }

    private record ParsedUrl(String host, String path) {}

    private static ParsedUrl parseUrl(String url) {
        if (url == null) return new ParsedUrl(null, "");
        String trimmed = url.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            try {
                URI uri = URI.create(trimmed.replace("{", "_").replace("}", "_").replace("$", "_"));
                return new ParsedUrl(uri.getHost(), uri.getPath() != null ? uri.getPath() : "/");
            } catch (Exception ignored) {
                int idx = trimmed.indexOf('/', 8);
                if (idx > 0) {
                    return new ParsedUrl(trimmed.substring(trimmed.indexOf("://") + 3, idx), trimmed.substring(idx));
                }
                return new ParsedUrl(trimmed.substring(trimmed.indexOf("://") + 3), "/");
            }
        }
        return new ParsedUrl(null, trimmed);
    }

    private static String matchServiceByHost(String host, Map<String, ServiceMapping> mappings,
                                             List<io.tracemap.core.model.GraphModels.RepoInfo> repos) {
        for (var entry : mappings.entrySet()) {
            for (String base : entry.getValue().baseUrls) {
                if (base.contains(host)) return entry.getKey();
            }
        }
        for (var r : repos) {
            if (host.equalsIgnoreCase(r.serviceName) || host.equalsIgnoreCase(r.name)) {
                return r.serviceName != null ? r.serviceName : r.name;
            }
        }
        return host;
    }

    @SuppressWarnings("unchecked")
    private Map<String, ServiceMapping> loadServiceMappings(List<io.tracemap.core.model.GraphModels.RepoInfo> repos) {
        Map<String, ServiceMapping> map = new LinkedHashMap<>();
        Yaml yaml = new Yaml();
        for (var r : repos) {
            Path p = Path.of(r.path, ".tracemap", "services.yml");
            if (Files.isRegularFile(p)) {
                try {
                    Object loaded = yaml.load(Files.readString(p, StandardCharsets.UTF_8));
                    if (loaded instanceof Map<?, ?> root && root.get("services") instanceof Map<?, ?> svcs) {
                        for (var e : svcs.entrySet()) {
                            ServiceMapping sm = new ServiceMapping();
                            sm.serviceName = String.valueOf(e.getKey());
                            if (e.getValue() instanceof Map<?, ?> props) {
                                if (props.get("base_urls") instanceof List<?> bu) {
                                    for (Object o : bu) sm.baseUrls.add(String.valueOf(o));
                                }
                                if (props.get("strip_prefixes") instanceof List<?> sp) {
                                    for (Object o : sp) sm.stripPrefixes.add(String.valueOf(o));
                                }
                            }
                            map.put(sm.serviceName, sm);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }
}
