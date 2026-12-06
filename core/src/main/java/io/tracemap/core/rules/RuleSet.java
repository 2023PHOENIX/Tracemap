package io.tracemap.core.rules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory representation of Tracemap YAML rules.
 */
public class RuleSet {
    public List<HttpClientRule> httpClients = new ArrayList<>();
    public List<MessagingRule> messaging = new ArrayList<>();
    public List<SqlRule> sql = new ArrayList<>();
    public List<EntrypointRule> entrypoints = new ArrayList<>();
    public List<IgnoreRule> ignore = new ArrayList<>();
    public List<OverrideRule> overrides = new ArrayList<>();
    public String rulesHash = "";

    public static class MatchSpec {
        public String type;
        public String method;
        public List<String> methods = new ArrayList<>();

        public boolean matches(String receiverType, String methodName) {
            if (type == null || receiverType == null) return false;
            if (!type.equals(receiverType) && !receiverType.endsWith("." + type)) {
                return false;
            }
            if (method != null && method.equals(methodName)) return true;
            return methods != null && methods.contains(methodName);
        }
    }

    public static class HttpClientRule {
        public String id;
        public MatchSpec match;
        public String httpMethod;
        public String httpMethodFrom; // "method_name"
        public Integer httpMethodArg;
        public int urlArg = 0;
        public Integer serviceHintArg;
    }

    public static class MessagingRule {
        public String id;
        public MatchSpec match;
        public String role = "publish"; // publish | consume
        public int topicArg = 0;
    }

    public static class SqlRule {
        public String id;
        public MatchSpec match;
        public int sqlArg = 0;
        public String intent; // read | write
        public Map<String, String> intentFromMethod = new LinkedHashMap<>();
    }

    public static class EntrypointRule {
        public String id;
        public String annotation;
        public String kind = "http"; // http | job | listener
        public String pathAttr = "value";
        public String methodAttr = "method";
    }

    public static class IgnoreRule {
        public String typeGlob;
        public String endpointGlob;
    }

    public static class OverrideRule {
        public String callSite; // fqn#method:line
        public String service;
        public String httpMethod;
        public String path;
    }
}
