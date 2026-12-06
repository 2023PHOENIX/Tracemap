package io.tracemap.core.rules;

import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Loads, merges, and evaluates Tracemap YAML rules.
 * Evaluation order: 1. user per-repo rules (.tracemap/rules/*.yml) -> 2. built-in rules (rules/builtin/*.yml).
 */
public class RulesEngine {
    private static final Yaml YAML = new Yaml();

    public RuleSet loadRules(Path repoRoot, Path builtinRulesDir) {
        RuleSet merged = new RuleSet();
        StringBuilder hashInput = new StringBuilder();

        // 1. Per-repo rules first (highest priority)
        if (repoRoot != null) {
            Path repoRulesDir = repoRoot.resolve(".tracemap").resolve("rules");
            loadDirectory(repoRulesDir, merged, hashInput);
        }

        // 2. Built-in rules
        if (builtinRulesDir != null) {
            loadDirectory(builtinRulesDir, merged, hashInput);
        }

        merged.rulesHash = sha256(hashInput.toString());
        return merged;
    }

    public List<String> validateYaml(String yamlContent) {
        List<String> errors = new ArrayList<>();
        try {
            Object obj = YAML.load(yamlContent);
            if (obj == null) return errors;
            if (!(obj instanceof Map<?, ?> map)) {
                errors.add("Root YAML must be a mapping");
                return errors;
            }
            Object ver = map.get("version");
            if (ver == null) {
                errors.add("Missing required 'version: 1' field");
            }
        } catch (Exception e) {
            errors.add("YAML syntax error: " + e.getMessage());
        }
        return errors;
    }

    private void loadDirectory(Path dir, RuleSet target, StringBuilder hashInput) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (var stream = Files.list(dir)) {
            List<Path> files = stream
                .filter(p -> Files.isRegularFile(p) && (p.toString().endsWith(".yml") || p.toString().endsWith(".yaml")))
                .sorted()
                .toList();
            for (Path p : files) {
                String content = Files.readString(p, StandardCharsets.UTF_8);
                hashInput.append(p.getFileName()).append(":").append(content).append("\n");
                parseInto(content, target);
            }
        } catch (Exception ignored) {
            // Skip unreadable rules dir
        }
    }

    @SuppressWarnings("unchecked")
    public void parseInto(String yamlContent, RuleSet target) {
        if (yamlContent == null || yamlContent.isBlank()) return;
        Object loaded = YAML.load(yamlContent);
        if (!(loaded instanceof Map<?, ?> root)) return;

        Object httpList = root.get("http_clients");
        if (httpList instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    RuleSet.HttpClientRule r = new RuleSet.HttpClientRule();
                    r.id = str(m.get("id"));
                    r.match = parseMatch(m.get("match"));
                    r.httpMethod = str(m.get("http_method"));
                    r.httpMethodFrom = str(m.get("http_method_from"));
                    r.httpMethodArg = intOrNull(m.get("http_method_arg"));
                    Integer ua = intOrNull(m.get("url_arg"));
                    r.urlArg = ua != null ? ua : 0;
                    r.serviceHintArg = intOrNull(m.get("service_hint_arg"));
                    if (r.match != null) target.httpClients.add(r);
                }
            }
        }

        Object msgList = root.get("messaging");
        if (msgList instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    RuleSet.MessagingRule r = new RuleSet.MessagingRule();
                    r.id = str(m.get("id"));
                    r.match = parseMatch(m.get("match"));
                    String role = str(m.get("role"));
                    if (role != null) r.role = role;
                    Integer ta = intOrNull(m.get("topic_arg"));
                    r.topicArg = ta != null ? ta : 0;
                    if (r.match != null) target.messaging.add(r);
                }
            }
        }

        Object sqlList = root.get("sql");
        if (sqlList instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    RuleSet.SqlRule r = new RuleSet.SqlRule();
                    r.id = str(m.get("id"));
                    r.match = parseMatch(m.get("match"));
                    Integer sa = intOrNull(m.get("sql_arg"));
                    r.sqlArg = sa != null ? sa : 0;
                    r.intent = str(m.get("intent"));
                    if (m.get("intent_from_method") instanceof Map<?, ?> imm) {
                        for (var e : imm.entrySet()) {
                            r.intentFromMethod.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                        }
                    }
                    if (r.match != null) target.sql.add(r);
                }
            }
        }

        Object epList = root.get("entrypoints");
        if (epList instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    RuleSet.EntrypointRule r = new RuleSet.EntrypointRule();
                    r.id = str(m.get("id"));
                    r.annotation = str(m.get("annotation"));
                    String kind = str(m.get("kind"));
                    if (kind != null) r.kind = kind;
                    String pa = str(m.get("path_attr"));
                    if (pa != null) r.pathAttr = pa;
                    String ma = str(m.get("method_attr"));
                    if (ma != null) r.methodAttr = ma;
                    if (r.annotation != null) target.entrypoints.add(r);
                }
            }
        }

        Object igList = root.get("ignore");
        if (igList instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    RuleSet.IgnoreRule r = new RuleSet.IgnoreRule();
                    r.typeGlob = str(m.get("type_glob"));
                    r.endpointGlob = str(m.get("endpoint_glob"));
                    target.ignore.add(r);
                }
            }
        }

        Object ovList = root.get("overrides");
        if (ovList instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    RuleSet.OverrideRule r = new RuleSet.OverrideRule();
                    r.callSite = str(m.get("call_site"));
                    if (m.get("resolves_to") instanceof Map<?, ?> rt) {
                        r.service = str(rt.get("service"));
                        r.httpMethod = str(rt.get("http_method"));
                        r.path = str(rt.get("path"));
                    }
                    if (r.callSite != null) target.overrides.add(r);
                }
            }
        }
    }

    public static boolean isTypeIgnored(RuleSet rules, String fqn) {
        if (fqn == null) return false;
        for (RuleSet.IgnoreRule r : rules.ignore) {
            if (r.typeGlob != null && globMatches(r.typeGlob, fqn)) return true;
        }
        return false;
    }

    public static boolean isEndpointIgnored(RuleSet rules, String path) {
        if (path == null) return false;
        for (RuleSet.IgnoreRule r : rules.ignore) {
            if (r.endpointGlob != null && globMatches(r.endpointGlob, path)) return true;
        }
        return false;
    }

    private static boolean globMatches(String glob, String value) {
        String regex = glob
            .replace(".", "\\.")
            .replace("**", ".*")
            .replace("*", "[^/.]*");
        return Pattern.matches(regex, value);
    }

    private static RuleSet.MatchSpec parseMatch(Object obj) {
        if (!(obj instanceof Map<?, ?> m)) return null;
        RuleSet.MatchSpec spec = new RuleSet.MatchSpec();
        spec.type = str(m.get("type"));
        spec.method = str(m.get("method"));
        if (m.get("methods") instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) spec.methods.add(String.valueOf(o));
            }
        }
        return spec;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Integer intOrNull(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
