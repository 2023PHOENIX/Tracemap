package io.tracemap.core.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class GraphModels {
    private GraphModels() {}

    public static class RepoInfo {
        public long id;
        public String name;
        public String serviceName;
        public String path;
        public String vcsCommit;
        public Map<String, Object> stack = new LinkedHashMap<>();
        public Long lastScanId;
        public String lastScannedAt;
        public Map<String, Integer> counts = new LinkedHashMap<>();
    }

    public static class ScanInfo {
        public long id;
        public long repoId;
        public String startedAt;
        public String finishedAt;
        public String status;
        public String analyzerVer;
        public String rulesHash;
        public Map<String, Object> stats = new LinkedHashMap<>();
        public String phase;
        public int progress;
        public String message;
    }

    public static class NodeDto {
        public long id;
        public Long repoId;
        public String repoName;
        public String kind;
        public String key;
        public String name;
        public Map<String, Object> attrs = new LinkedHashMap<>();
        public Long fileId;
        public String filePath;
        public Integer line;
        public boolean collapsed;
    }

    public static class EvidenceDto {
        public long id;
        public long edgeId;
        public long fileId;
        public String file;
        public int line;
        public String snippet;
    }

    public static class EdgeDto {
        public long id;
        public long from;
        public long to;
        public String kind;
        public String confidence;
        public String source;
        public Map<String, Object> attrs = new LinkedHashMap<>();
        public List<EvidenceDto> evidence = new ArrayList<>();
    }

    public static class LineageResponse {
        public long root;
        public List<NodeDto> nodes = new ArrayList<>();
        public List<EdgeDto> edges = new ArrayList<>();
    }

    public static class UnresolvedPatternGroup {
        public String patternKey;
        public String category;
        public int count;
        public List<UnresolvedOccurrence> examples = new ArrayList<>();
    }

    public static class UnresolvedOccurrence {
        public long id;
        public long repoId;
        public Long nodeId;
        public String methodName;
        public String file;
        public int line;
        public String category;
        public String patternKey;
        public Map<String, Object> detail = new LinkedHashMap<>();
    }

    public static class CoverageReport {
        public long repoId;
        public int endpointsFound;
        public int jobsFound;
        public int listenersFound;
        public int tablesFound;
        public int topicsFound;
        public int externalCallsFound;
        public int linkedExternalCalls;
        public int unresolvedCount;
        public double resolutionRate;
        public List<UnresolvedPatternGroup> unresolvedPatterns = new ArrayList<>();
    }
}
