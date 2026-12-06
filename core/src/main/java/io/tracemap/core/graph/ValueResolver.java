package io.tracemap.core.graph;

import io.tracemap.analyzer.model.FactModels.ArgExpr;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stage 6: Partial evaluation of URLs, topic names, and SQL strings from constants, @Value, config, and concat.
 */
public class ValueResolver {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");

    public record ResolvedValue(String value, boolean isPartial, boolean isUnresolved) {}

    private final Map<String, String> constants;
    private final Map<String, String> configProps;

    public ValueResolver(Map<String, String> constants, Map<String, String> configProps) {
        this.constants = constants;
        this.configProps = configProps;
    }

    public ResolvedValue resolveStringTemplate(String raw) {
        if (raw == null) return new ResolvedValue(null, false, true);
        Matcher m = PLACEHOLDER.matcher(raw);
        StringBuilder sb = new StringBuilder();
        boolean partial = false;
        while (m.find()) {
            String key = m.group(1).trim();
            String defVal = m.group(2);
            String val = configProps.get(key);
            if (val == null) val = configProps.get(key.toLowerCase());
            if (val == null && defVal != null) val = defVal;
            if (val != null && !"<REDACTED>".equals(val)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(val));
            } else {
                partial = true;
                m.appendReplacement(sb, Matcher.quoteReplacement("${" + key + "}"));
            }
        }
        m.appendTail(sb);
        String result = sb.toString();
        boolean hasUnresolvedPlaceholder = PLACEHOLDER.matcher(result).find();
        return new ResolvedValue(result, partial || hasUnresolvedPlaceholder, false);
    }

    public ResolvedValue resolveArg(ArgExpr expr, Map<String, String> fieldValues) {
        if (expr == null) return new ResolvedValue(null, false, true);
        return switch (expr.kind) {
            case "literal" -> resolveStringTemplate(expr.value);
            case "const" -> {
                String val = constants.get(expr.value);
                if (val == null && expr.value != null && expr.value.contains("#")) {
                    String shortSuffix = "#" + expr.value.substring(expr.value.indexOf('#') + 1);
                    for (var e : constants.entrySet()) {
                        if (e.getKey().endsWith(shortSuffix)) {
                            val = e.getValue();
                            break;
                        }
                    }
                }
                yield val != null ? resolveStringTemplate(val) : new ResolvedValue(null, false, true);
            }
            case "name" -> {
                if (fieldValues != null && fieldValues.containsKey(expr.value)) {
                    yield resolveStringTemplate(fieldValues.get(expr.value));
                }
                // Check if it's a constant in current/any class
                for (var e : constants.entrySet()) {
                    if (e.getKey().endsWith("#" + expr.value)) {
                        yield resolveStringTemplate(e.getValue());
                    }
                }
                yield new ResolvedValue("{?}", true, false);
            }
            case "env" -> {
                String val = configProps.get(expr.value);
                yield val != null ? new ResolvedValue(val, false, false)
                    : new ResolvedValue("${" + expr.value + "}", true, false);
            }
            case "concat" -> {
                StringBuilder sb = new StringBuilder();
                boolean partial = false;
                for (ArgExpr part : expr.parts) {
                    ResolvedValue rv = resolveArg(part, fieldValues);
                    if (rv.isUnresolved() || rv.value() == null) {
                        sb.append("{?}");
                        partial = true;
                    } else {
                        sb.append(rv.value());
                        if (rv.isPartial()) partial = true;
                    }
                }
                String combined = sb.toString();
                if (combined.equals("{?}")) yield new ResolvedValue(null, false, true);
                yield new ResolvedValue(combined, partial, false);
            }
            case "format" -> {
                if (expr.parts.isEmpty()) yield new ResolvedValue(null, false, true);
                ResolvedValue fmt = resolveArg(expr.parts.get(0), fieldValues);
                if (fmt.value() == null) yield new ResolvedValue(null, false, true);
                String s = fmt.value();
                int idx = 1;
                while (s.contains("%s") && idx < expr.parts.size()) {
                    ResolvedValue arg = resolveArg(expr.parts.get(idx++), fieldValues);
                    s = s.replaceFirst("%s", Matcher.quoteReplacement(arg.value() != null ? arg.value() : "{?}"));
                }
                yield new ResolvedValue(s, s.contains("{?}") || fmt.isPartial(), false);
            }
            default -> new ResolvedValue(null, false, true);
        };
    }
}
