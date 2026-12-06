package io.tracemap.analyzer.extractors;

import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Extracts configuration properties from application*.yml|yaml|properties and .tracemap/env.yml.
 * Redacts values whose keys match secret patterns (password|secret|token|key|credential).
 */
public class ConfigExtractor {
    private static final Pattern SECRET_KEY = Pattern.compile("(?i).*(password|secret|token|api[-_.]?key|credential).*");
    private static final Yaml YAML = new Yaml();

    public Map<String, String> extract(Path file) {
        Map<String, String> result = new LinkedHashMap<>();
        String fn = file.getFileName().toString().toLowerCase(Locale.ROOT);
        try {
            if (fn.endsWith(".yml") || fn.endsWith(".yaml")) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                for (Object doc : YAML.loadAll(content)) {
                    if (doc instanceof Map<?, ?> map) {
                        flatten("", map, result);
                    }
                }
            } else if (fn.endsWith(".properties")) {
                Properties props = new Properties();
                try (var r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    props.load(r);
                }
                for (String name : props.stringPropertyNames()) {
                    putRedacted(result, name, props.getProperty(name));
                }
            }
        } catch (Exception ignored) {
            // Best-effort config parsing
        }
        return result;
    }

    private void flatten(String prefix, Map<?, ?> map, Map<String, String> out) {
        for (var entry : map.entrySet()) {
            String key = prefix.isEmpty() ? String.valueOf(entry.getKey()) : prefix + "." + entry.getKey();
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) {
                flatten(key, nested, out);
            } else if (val instanceof List<?> list) {
                for (int i = 0; i < list.size(); i++) {
                    Object item = list.get(i);
                    if (item instanceof Map<?, ?> nm) {
                        flatten(key + "[" + i + "]", nm, out);
                    } else if (item != null) {
                        putRedacted(out, key + "[" + i + "]", String.valueOf(item));
                    }
                }
            } else if (val != null) {
                putRedacted(out, key, String.valueOf(val));
            }
        }
    }

    private void putRedacted(Map<String, String> out, String key, String value) {
        if (SECRET_KEY.matcher(key).matches()) {
            out.put(key, "<REDACTED>");
        } else {
            out.put(key, value);
        }
    }
}
