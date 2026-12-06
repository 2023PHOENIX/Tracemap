package io.tracemap.core.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.tracemap.core.model.Confidence;
import io.tracemap.core.model.GraphModels.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * SQLite persistence layer for Tracemap: repos, scans, file facts cache, nodes, edges, evidence,
 * unresolved items, FTS5 search, and recursive CTE lineage queries.
 */
public class TracemapStore implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Path dbPath;
    private final Connection conn;

    public TracemapStore(Path dbPath) throws SQLException {
        this.dbPath = dbPath;
        try {
            if (dbPath.getParent() != null) {
                Files.createDirectories(dbPath.getParent());
            }
        } catch (Exception e) {
            throw new SQLException("Failed to create DB directory: " + dbPath.getParent(), e);
        }
        this.conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
            st.execute("PRAGMA journal_mode = WAL");
            st.execute("PRAGMA synchronous = NORMAL");
        }
        initSchema();
    }

    public Path getDbPath() {
        return dbPath;
    }

    private void initSchema() throws SQLException {
        String[] ddl = {
            """
            CREATE TABLE IF NOT EXISTS repos (
              id            INTEGER PRIMARY KEY,
              name          TEXT NOT NULL,
              service_name  TEXT,
              path          TEXT NOT NULL UNIQUE,
              vcs_commit    TEXT,
              stack_json    TEXT,
              last_scan_id  INTEGER
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS scans (
              id            INTEGER PRIMARY KEY,
              repo_id       INTEGER NOT NULL REFERENCES repos(id) ON DELETE CASCADE,
              started_at    TEXT,
              finished_at   TEXT,
              status        TEXT CHECK(status IN ('running','done','failed','cancelled')),
              analyzer_ver  TEXT,
              rules_hash    TEXT,
              stats_json    TEXT
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS files (
              id            INTEGER PRIMARY KEY,
              repo_id       INTEGER NOT NULL REFERENCES repos(id) ON DELETE CASCADE,
              rel_path      TEXT NOT NULL,
              sha256        TEXT NOT NULL,
              lang          TEXT,
              parse_status  TEXT,
              facts_json    BLOB,
              UNIQUE(repo_id, rel_path)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS nodes (
              id            INTEGER PRIMARY KEY,
              repo_id       INTEGER REFERENCES repos(id) ON DELETE CASCADE,
              kind          TEXT NOT NULL,
              key           TEXT NOT NULL,
              name          TEXT NOT NULL,
              attrs_json    TEXT,
              file_id       INTEGER REFERENCES files(id) ON DELETE SET NULL,
              line          INTEGER,
              UNIQUE(kind, key)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS edges (
              id            INTEGER PRIMARY KEY,
              src_id        INTEGER NOT NULL REFERENCES nodes(id) ON DELETE CASCADE,
              dst_id        INTEGER NOT NULL REFERENCES nodes(id) ON DELETE CASCADE,
              kind          TEXT NOT NULL,
              confidence    TEXT NOT NULL,
              source        TEXT NOT NULL,
              attrs_json    TEXT,
              UNIQUE(src_id, dst_id, kind)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS evidence (
              id            INTEGER PRIMARY KEY,
              edge_id       INTEGER NOT NULL REFERENCES edges(id) ON DELETE CASCADE,
              file_id       INTEGER NOT NULL REFERENCES files(id) ON DELETE CASCADE,
              line          INTEGER NOT NULL,
              snippet       TEXT
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS unresolved (
              id            INTEGER PRIMARY KEY,
              repo_id       INTEGER NOT NULL REFERENCES repos(id) ON DELETE CASCADE,
              node_id       INTEGER REFERENCES nodes(id) ON DELETE SET NULL,
              file_id       INTEGER REFERENCES files(id) ON DELETE SET NULL,
              line          INTEGER,
              category      TEXT,
              pattern_key   TEXT,
              detail_json   TEXT
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS suggestions (
              id            INTEGER PRIMARY KEY,
              unresolved_id INTEGER REFERENCES unresolved(id) ON DELETE CASCADE,
              proposal_yaml TEXT,
              rationale     TEXT,
              status        TEXT CHECK(status IN ('pending','approved','rejected'))
            )
            """,
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS node_fts USING fts5(
              name, key, content='nodes', content_rowid='id'
            )
            """,
            """
            CREATE TRIGGER IF NOT EXISTS nodes_ai AFTER INSERT ON nodes BEGIN
              INSERT INTO node_fts(rowid, name, key) VALUES (new.id, new.name, new.key);
            END
            """,
            """
            CREATE TRIGGER IF NOT EXISTS nodes_ad AFTER DELETE ON nodes BEGIN
              INSERT INTO node_fts(node_fts, rowid, name, key) VALUES('delete', old.id, old.name, old.key);
            END
            """,
            """
            CREATE TRIGGER IF NOT EXISTS nodes_au AFTER UPDATE ON nodes BEGIN
              INSERT INTO node_fts(node_fts, rowid, name, key) VALUES('delete', old.id, old.name, old.key);
              INSERT INTO node_fts(rowid, name, key) VALUES (new.id, new.name, new.key);
            END
            """,
            "CREATE INDEX IF NOT EXISTS idx_edges_src ON edges(src_id, kind)",
            "CREATE INDEX IF NOT EXISTS idx_edges_dst ON edges(dst_id, kind)",
            "CREATE INDEX IF NOT EXISTS idx_nodes_repo_kind ON nodes(repo_id, kind)",
            "CREATE INDEX IF NOT EXISTS idx_unresolved_repo ON unresolved(repo_id, pattern_key)"
        };
        try (Statement st = conn.createStatement()) {
            for (String sql : ddl) {
                st.execute(sql);
            }
        }
    }

    // ---- Repos ----

    public synchronized RepoInfo upsertRepo(String name, String serviceName, String absPath,
                                            String vcsCommit, Map<String, Object> stack) throws SQLException {
        String stackJson = toJson(stack);
        String sql = """
            INSERT INTO repos(name, service_name, path, vcs_commit, stack_json)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(path) DO UPDATE SET
              name = excluded.name,
              service_name = COALESCE(excluded.service_name, repos.service_name),
              vcs_commit = excluded.vcs_commit,
              stack_json = excluded.stack_json
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, name);
            ps.setString(2, serviceName);
            ps.setString(3, absPath);
            ps.setString(4, vcsCommit);
            ps.setString(5, stackJson);
            ps.executeUpdate();
        }
        return getRepoByPath(absPath);
    }

    public synchronized RepoInfo getRepoByPath(String absPath) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM repos WHERE path = ?")) {
            ps.setString(1, absPath);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    RepoInfo info = mapRepo(rs);
                    populateRepoCounts(info);
                    return info;
                }
            }
        }
        return null;
    }

    public synchronized RepoInfo getRepo(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM repos WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    RepoInfo info = mapRepo(rs);
                    populateRepoCounts(info);
                    return info;
                }
            }
        }
        return null;
    }

    public synchronized List<RepoInfo> listRepos() throws SQLException {
        List<RepoInfo> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM repos ORDER BY id DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                RepoInfo info = mapRepo(rs);
                populateRepoCounts(info);
                list.add(info);
            }
        }
        return list;
    }

    public synchronized void updateRepoServiceName(long repoId, String serviceName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE repos SET service_name = ? WHERE id = ?")) {
            ps.setString(1, serviceName);
            ps.setLong(2, repoId);
            ps.executeUpdate();
        }
    }

    public synchronized boolean deleteRepo(long repoId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM repos WHERE id = ?")) {
            ps.setLong(1, repoId);
            int deleted = ps.executeUpdate();
            cleanupOrphanSharedNodes();
            return deleted > 0;
        }
    }

    private void populateRepoCounts(RepoInfo info) throws SQLException {
        if (info.lastScanId != null) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT finished_at FROM scans WHERE id = ?")) {
                ps.setLong(1, info.lastScanId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) info.lastScannedAt = rs.getString(1);
                }
            }
        }
        String countSql = "SELECT kind, COUNT(*) FROM nodes WHERE repo_id = ? GROUP BY kind";
        try (PreparedStatement ps = conn.prepareStatement(countSql)) {
            ps.setLong(1, info.id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    info.counts.put(rs.getString(1), rs.getInt(2));
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM unresolved WHERE repo_id = ?")) {
            ps.setLong(1, info.id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) info.counts.put("UNRESOLVED_ITEMS", rs.getInt(1));
            }
        }
    }

    private RepoInfo mapRepo(ResultSet rs) throws SQLException {
        RepoInfo r = new RepoInfo();
        r.id = rs.getLong("id");
        r.name = rs.getString("name");
        r.serviceName = rs.getString("service_name");
        r.path = rs.getString("path");
        r.vcsCommit = rs.getString("vcs_commit");
        r.stack = fromJsonMap(rs.getString("stack_json"));
        long scanId = rs.getLong("last_scan_id");
        r.lastScanId = rs.wasNull() ? null : scanId;
        return r;
    }

    // ---- Scans ----

    public synchronized long createScan(long repoId, String analyzerVer, String rulesHash) throws SQLException {
        String sql = "INSERT INTO scans(repo_id, started_at, status, analyzer_ver, rules_hash) VALUES (?, ?, 'running', ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, repoId);
            ps.setString(2, Instant.now().toString());
            ps.setString(3, analyzerVer);
            ps.setString(4, rulesHash);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    public synchronized void finishScan(long scanId, long repoId, String status, Map<String, Object> stats) throws SQLException {
        String sql = "UPDATE scans SET finished_at = ?, status = ?, stats_json = ? WHERE id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, Instant.now().toString());
            ps.setString(2, status);
            ps.setString(3, toJson(stats));
            ps.setLong(4, scanId);
            ps.executeUpdate();
        }
        if ("done".equals(status)) {
            try (PreparedStatement ps = conn.prepareStatement("UPDATE repos SET last_scan_id = ? WHERE id = ?")) {
                ps.setLong(1, scanId);
                ps.setLong(2, repoId);
                ps.executeUpdate();
            }
        }
    }

    public synchronized ScanInfo getScan(long scanId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM scans WHERE id = ?")) {
            ps.setLong(1, scanId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    ScanInfo s = new ScanInfo();
                    s.id = rs.getLong("id");
                    s.repoId = rs.getLong("repo_id");
                    s.startedAt = rs.getString("started_at");
                    s.finishedAt = rs.getString("finished_at");
                    s.status = rs.getString("status");
                    s.analyzerVer = rs.getString("analyzer_ver");
                    s.rulesHash = rs.getString("rules_hash");
                    s.stats = fromJsonMap(rs.getString("stats_json"));
                    return s;
                }
            }
        }
        return null;
    }

    // ---- File cache ----

    public record CachedFile(long id, String relPath, String sha256, String lang, String parseStatus, byte[] factsJson) {}

    public synchronized Map<String, CachedFile> getFilesByRepo(long repoId) throws SQLException {
        Map<String, CachedFile> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT id, rel_path, sha256, lang, parse_status, facts_json FROM files WHERE repo_id = ?")) {
            ps.setLong(1, repoId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    CachedFile cf = new CachedFile(
                        rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getBytes(6)
                    );
                    map.put(cf.relPath(), cf);
                }
            }
        }
        return map;
    }

    public synchronized long upsertFile(long repoId, String relPath, String sha256, String lang,
                                       String parseStatus, byte[] factsJson) throws SQLException {
        String sql = """
            INSERT INTO files(repo_id, rel_path, sha256, lang, parse_status, facts_json)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(repo_id, rel_path) DO UPDATE SET
              sha256 = excluded.sha256,
              lang = excluded.lang,
              parse_status = excluded.parse_status,
              facts_json = excluded.facts_json
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, repoId);
            ps.setString(2, relPath);
            ps.setString(3, sha256);
            ps.setString(4, lang);
            ps.setString(5, parseStatus);
            ps.setBytes(6, factsJson);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM files WHERE repo_id = ? AND rel_path = ?")) {
            ps.setLong(1, repoId);
            ps.setString(2, relPath);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public synchronized void deleteMissingFiles(long repoId, Set<String> activeRelPaths) throws SQLException {
        Map<String, CachedFile> existing = getFilesByRepo(repoId);
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM files WHERE id = ?")) {
            for (CachedFile cf : existing.values()) {
                if (!activeRelPaths.contains(cf.relPath())) {
                    ps.setLong(1, cf.id());
                    ps.addBatch();
                }
            }
            ps.executeBatch();
        }
    }

    // ---- Transactional graph write ----

    public interface GraphWriteCallback {
        void execute(GraphWriter writer) throws SQLException;
    }

    public synchronized void writeInTransaction(GraphWriteCallback callback) throws SQLException {
        boolean oldAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            callback.execute(new GraphWriter(conn));
            conn.commit();
        } catch (Exception e) {
            conn.rollback();
            if (e instanceof SQLException se) throw se;
            throw new SQLException("Transaction failed", e);
        } finally {
            conn.setAutoCommit(oldAutoCommit);
        }
    }

    public static class GraphWriter {
        private final Connection conn;

        GraphWriter(Connection conn) {
            this.conn = conn;
        }

        public void clearRepoGraph(long repoId) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM unresolved WHERE repo_id = ?")) {
                ps.setLong(1, repoId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM nodes WHERE repo_id = ?")) {
                ps.setLong(1, repoId);
                ps.executeUpdate();
            }
            cleanupOrphanSharedNodes(conn);
        }

        public void clearCrossRepoLinks() throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM edges WHERE kind = 'LINKS_TO'")) {
                ps.executeUpdate();
            }
        }

        public long upsertNode(Long repoId, String kind, String key, String name,
                               Map<String, Object> attrs, Long fileId, Integer line) throws SQLException {
            String sql = """
                INSERT INTO nodes(repo_id, kind, key, name, attrs_json, file_id, line)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(kind, key) DO UPDATE SET
                  repo_id = COALESCE(excluded.repo_id, nodes.repo_id),
                  name = excluded.name,
                  attrs_json = excluded.attrs_json,
                  file_id = COALESCE(excluded.file_id, nodes.file_id),
                  line = COALESCE(excluded.line, nodes.line)
                """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (repoId == null) ps.setNull(1, Types.INTEGER); else ps.setLong(1, repoId);
                ps.setString(2, kind);
                ps.setString(3, key);
                ps.setString(4, name);
                ps.setString(5, toJson(attrs));
                if (fileId == null) ps.setNull(6, Types.INTEGER); else ps.setLong(6, fileId);
                if (line == null) ps.setNull(7, Types.INTEGER); else ps.setInt(7, line);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM nodes WHERE kind = ? AND key = ?")) {
                ps.setString(1, kind);
                ps.setString(2, key);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }

        public long upsertEdge(long srcId, long dstId, String kind, String confidence,
                               String source, Map<String, Object> attrs) throws SQLException {
            String sql = """
                INSERT INTO edges(src_id, dst_id, kind, confidence, source, attrs_json)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(src_id, dst_id, kind) DO UPDATE SET
                  confidence = excluded.confidence,
                  source = excluded.source,
                  attrs_json = excluded.attrs_json
                """;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, srcId);
                ps.setLong(2, dstId);
                ps.setString(3, kind);
                ps.setString(4, confidence);
                ps.setString(5, source);
                ps.setString(6, toJson(attrs));
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM edges WHERE src_id = ? AND dst_id = ? AND kind = ?")) {
                ps.setLong(1, srcId);
                ps.setLong(2, dstId);
                ps.setString(3, kind);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        }

        public void addEvidence(long edgeId, long fileId, int line, String snippet) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO evidence(edge_id, file_id, line, snippet) VALUES (?, ?, ?, ?)")) {
                ps.setLong(1, edgeId);
                ps.setLong(2, fileId);
                ps.setInt(3, line);
                ps.setString(4, snippet);
                ps.executeUpdate();
            }
        }

        public void addUnresolved(long repoId, Long nodeId, Long fileId, int line,
                                  String category, String patternKey, Map<String, Object> detail) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO unresolved(repo_id, node_id, file_id, line, category, pattern_key, detail_json) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setLong(1, repoId);
                if (nodeId == null) ps.setNull(2, Types.INTEGER); else ps.setLong(2, nodeId);
                if (fileId == null) ps.setNull(3, Types.INTEGER); else ps.setLong(3, fileId);
                ps.setInt(4, line);
                ps.setString(5, category);
                ps.setString(6, patternKey);
                ps.setString(7, toJson(detail));
                ps.executeUpdate();
            }
        }
    }

    private void cleanupOrphanSharedNodes() throws SQLException {
        cleanupOrphanSharedNodes(conn);
    }

    private static void cleanupOrphanSharedNodes(Connection conn) throws SQLException {
        String sql = """
            DELETE FROM nodes
            WHERE repo_id IS NULL
              AND id NOT IN (SELECT src_id FROM edges UNION SELECT dst_id FROM edges)
            """;
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    // ---- Queries ----

    public synchronized List<NodeDto> queryNodes(long repoId, String kind, String query, int limit, int offset) throws SQLException {
        List<NodeDto> out = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
            SELECT n.*, f.rel_path AS file_path, r.name AS repo_name
            FROM nodes n
            LEFT JOIN files f ON f.id = n.file_id
            LEFT JOIN repos r ON r.id = n.repo_id
            """);
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" JOIN node_fts fts ON fts.rowid = n.id ");
        }
        List<String> where = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        if ("TABLE".equals(kind) || "TOPIC".equals(kind)) {
            // Tables and topics are shared (repo_id IS NULL) or linked from this repo's nodes
            where.add("""
                (n.repo_id = ? OR (n.repo_id IS NULL AND n.id IN (
                  SELECT e.dst_id FROM edges e JOIN nodes sn ON sn.id = e.src_id WHERE sn.repo_id = ?
                  UNION
                  SELECT e.src_id FROM edges e JOIN nodes dn ON dn.id = e.dst_id WHERE dn.repo_id = ?
                )))
                """);
            params.add(repoId);
            params.add(repoId);
            params.add(repoId);
        } else {
            where.add("n.repo_id = ?");
            params.add(repoId);
        }
        if (kind != null && !kind.isBlank()) {
            where.add("n.kind = ?");
            params.add(kind);
        }
        if (hasQuery) {
            where.add("node_fts MATCH ?");
            params.add(toFtsQuery(query));
        }
        if (!where.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", where));
        }
        sql.append(" ORDER BY n.name ASC LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapNode(rs));
                }
            }
        }
        return out;
    }

    public synchronized List<NodeDto> listAllNodesByKind(String kind) throws SQLException {
        List<NodeDto> out = new ArrayList<>();
        String sql = """
            SELECT n.*, f.rel_path AS file_path, r.name AS repo_name
            FROM nodes n
            LEFT JOIN files f ON f.id = n.file_id
            LEFT JOIN repos r ON r.id = n.repo_id
            WHERE n.kind = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, kind);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapNode(rs));
                }
            }
        }
        return out;
    }

    public synchronized NodeDto getNode(long nodeId) throws SQLException {
        String sql = """
            SELECT n.*, f.rel_path AS file_path, r.name AS repo_name
            FROM nodes n
            LEFT JOIN files f ON f.id = n.file_id
            LEFT JOIN repos r ON r.id = n.repo_id
            WHERE n.id = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nodeId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return mapNode(rs);
            }
        }
        return null;
    }

    public synchronized LineageResponse getLineage(long rootId, String dir, int depth,
                                                   Set<String> allowedKinds, String minConfidence) throws SQLException {
        LineageResponse resp = new LineageResponse();
        resp.root = rootId;
        int minRank = Confidence.parse(minConfidence).rank();
        boolean upstream = "up".equalsIgnoreCase(dir);

        String cteSql = upstream ? """
            WITH RECURSIVE walk(node_id, depth, path) AS (
              SELECT ?, 0, ',' || ? || ','
              UNION ALL
              SELECT e.src_id, w.depth + 1, w.path || e.src_id || ','
              FROM walk w
              JOIN edges e ON e.dst_id = w.node_id
              WHERE w.depth < ?
                AND instr(w.path, ',' || e.src_id || ',') = 0
            )
            SELECT DISTINCT node_id FROM walk
            """ : """
            WITH RECURSIVE walk(node_id, depth, path) AS (
              SELECT ?, 0, ',' || ? || ','
              UNION ALL
              SELECT e.dst_id, w.depth + 1, w.path || e.dst_id || ','
              FROM walk w
              JOIN edges e ON e.src_id = w.node_id
              WHERE w.depth < ?
                AND instr(w.path, ',' || e.dst_id || ',') = 0
            )
            SELECT DISTINCT node_id FROM walk
            """;

        Set<Long> nodeIds = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(cteSql)) {
            ps.setLong(1, rootId);
            ps.setLong(2, rootId);
            ps.setInt(3, Math.max(1, Math.min(depth, 10)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    nodeIds.add(rs.getLong(1));
                }
            }
        }
        if (nodeIds.isEmpty()) return resp;

        Map<Long, NodeDto> nodeMap = loadNodesByIds(nodeIds);
        String placeholders = String.join(",", Collections.nCopies(nodeIds.size(), "?"));
        String edgeSql = "SELECT * FROM edges WHERE src_id IN (" + placeholders + ") AND dst_id IN (" + placeholders + ")";
        List<EdgeDto> edges = new ArrayList<>();
        List<Long> edgeIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(edgeSql)) {
            int idx = 1;
            for (Long id : nodeIds) ps.setLong(idx++, id);
            for (Long id : nodeIds) ps.setLong(idx++, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String conf = rs.getString("confidence");
                    if (Confidence.parse(conf).rank() < minRank) continue;
                    EdgeDto e = new EdgeDto();
                    e.id = rs.getLong("id");
                    e.from = rs.getLong("src_id");
                    e.to = rs.getLong("dst_id");
                    e.kind = rs.getString("kind");
                    e.confidence = conf;
                    e.source = rs.getString("source");
                    e.attrs = fromJsonMap(rs.getString("attrs_json"));
                    edges.add(e);
                    edgeIds.add(e.id);
                }
            }
        }

        // Load evidence for edges
        Map<Long, List<EvidenceDto>> evMap = loadEvidenceByEdgeIds(edgeIds);
        for (EdgeDto e : edges) {
            e.evidence = evMap.getOrDefault(e.id, List.of());
        }

        // Filter by allowedKinds if specified (always keep root)
        if (allowedKinds != null && !allowedKinds.isEmpty()) {
            Set<Long> keptIds = new LinkedHashSet<>();
            for (NodeDto n : nodeMap.values()) {
                if (n.id == rootId || allowedKinds.contains(n.kind)) {
                    keptIds.add(n.id);
                }
            }
            edges.removeIf(e -> !keptIds.contains(e.from) || !keptIds.contains(e.to));
            nodeMap.keySet().retainAll(keptIds);
        }

        resp.nodes.addAll(nodeMap.values());
        resp.edges.addAll(edges);
        return resp;
    }

    public synchronized List<List<Long>> findShortestPaths(long fromId, long toId, int maxDepth) throws SQLException {
        // BFS over edges
        Map<Long, List<Long>> adj = new HashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT src_id, dst_id FROM edges")) {
            while (rs.next()) {
                adj.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getLong(2));
            }
        }
        Queue<List<Long>> q = new ArrayDeque<>();
        q.add(List.of(fromId));
        Set<Long> visited = new HashSet<>();
        visited.add(fromId);
        List<List<Long>> results = new ArrayList<>();
        int foundDepth = Integer.MAX_VALUE;

        while (!q.isEmpty()) {
            List<Long> path = q.poll();
            if (path.size() - 1 > foundDepth || path.size() - 1 > maxDepth) continue;
            long curr = path.get(path.size() - 1);
            if (curr == toId) {
                foundDepth = path.size() - 1;
                results.add(path);
                continue;
            }
            for (long next : adj.getOrDefault(curr, List.of())) {
                if (!path.contains(next)) {
                    List<Long> nextPath = new ArrayList<>(path);
                    nextPath.add(next);
                    q.add(nextPath);
                    visited.add(next);
                }
            }
        }
        return results;
    }

    public synchronized CoverageReport getCoverageReport(long repoId) throws SQLException {
        CoverageReport report = new CoverageReport();
        report.repoId = repoId;

        try (PreparedStatement ps = conn.prepareStatement("SELECT kind, COUNT(*) FROM nodes WHERE repo_id = ? GROUP BY kind")) {
            ps.setLong(1, repoId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    switch (rs.getString(1)) {
                        case "ENDPOINT" -> report.endpointsFound = rs.getInt(2);
                        case "JOB" -> report.jobsFound = rs.getInt(2);
                        case "LISTENER" -> report.listenersFound = rs.getInt(2);
                    }
                }
            }
        }

        // Tables & topics reachable from repo
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT n.kind, COUNT(DISTINCT n.id)
            FROM nodes n
            JOIN edges e ON (e.dst_id = n.id OR e.src_id = n.id)
            JOIN nodes rn ON (rn.id = e.src_id OR rn.id = e.dst_id)
            WHERE rn.repo_id = ? AND n.kind IN ('TABLE','TOPIC','EXTERNAL_ENDPOINT')
            GROUP BY n.kind
            """)) {
            ps.setLong(1, repoId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    switch (rs.getString(1)) {
                        case "TABLE" -> report.tablesFound = rs.getInt(2);
                        case "TOPIC" -> report.topicsFound = rs.getInt(2);
                        case "EXTERNAL_ENDPOINT" -> report.externalCallsFound = rs.getInt(2);
                    }
                }
            }
        }

        // Linked external calls
        try (PreparedStatement ps = conn.prepareStatement("""
            SELECT COUNT(DISTINCT ext.id)
            FROM nodes ext
            JOIN edges e_out ON e_out.dst_id = ext.id
            JOIN nodes src ON src.id = e_out.src_id
            JOIN edges e_link ON e_link.src_id = ext.id AND e_link.kind = 'LINKS_TO'
            WHERE src.repo_id = ? AND ext.kind = 'EXTERNAL_ENDPOINT'
            """)) {
            ps.setLong(1, repoId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) report.linkedExternalCalls = rs.getInt(1);
            }
        }

        // Unresolved grouped by pattern_key
        String unresSql = """
            SELECT u.*, f.rel_path, n.name AS method_name
            FROM unresolved u
            LEFT JOIN files f ON f.id = u.file_id
            LEFT JOIN nodes n ON n.id = u.node_id
            WHERE u.repo_id = ?
            ORDER BY u.pattern_key, u.line
            """;
        Map<String, UnresolvedPatternGroup> groups = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(unresSql)) {
            ps.setLong(1, repoId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    report.unresolvedCount++;
                    UnresolvedOccurrence occ = new UnresolvedOccurrence();
                    occ.id = rs.getLong("id");
                    occ.repoId = rs.getLong("repo_id");
                    long nid = rs.getLong("node_id");
                    occ.nodeId = rs.wasNull() ? null : nid;
                    occ.methodName = rs.getString("method_name");
                    occ.file = rs.getString("rel_path");
                    occ.line = rs.getInt("line");
                    occ.category = rs.getString("category");
                    occ.patternKey = rs.getString("pattern_key");
                    occ.detail = fromJsonMap(rs.getString("detail_json"));

                    String gKey = (occ.patternKey != null ? occ.patternKey : occ.category);
                    UnresolvedPatternGroup g = groups.computeIfAbsent(gKey, k -> {
                        UnresolvedPatternGroup ng = new UnresolvedPatternGroup();
                        ng.patternKey = occ.patternKey;
                        ng.category = occ.category;
                        return ng;
                    });
                    g.count++;
                    if (g.examples.size() < 5) {
                        g.examples.add(occ);
                    }
                }
            }
        }
        report.unresolvedPatterns.addAll(groups.values());
        report.unresolvedPatterns.sort((a, b) -> Integer.compare(b.count, a.count));

        int totalSinks = report.tablesFound + report.topicsFound + report.externalCallsFound + report.unresolvedCount;
        report.resolutionRate = totalSinks == 0 ? 1.0 :
            (double) (totalSinks - report.unresolvedCount) / totalSinks;

        return report;
    }

    private Map<Long, NodeDto> loadNodesByIds(Set<Long> ids) throws SQLException {
        Map<Long, NodeDto> map = new LinkedHashMap<>();
        if (ids.isEmpty()) return map;
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        String sql = """
            SELECT n.*, f.rel_path AS file_path, r.name AS repo_name
            FROM nodes n
            LEFT JOIN files f ON f.id = n.file_id
            LEFT JOIN repos r ON r.id = n.repo_id
            WHERE n.id IN (""" + placeholders + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            for (Long id : ids) ps.setLong(i++, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    NodeDto n = mapNode(rs);
                    map.put(n.id, n);
                }
            }
        }
        return map;
    }

    private Map<Long, List<EvidenceDto>> loadEvidenceByEdgeIds(List<Long> edgeIds) throws SQLException {
        Map<Long, List<EvidenceDto>> map = new HashMap<>();
        if (edgeIds.isEmpty()) return map;
        String placeholders = String.join(",", Collections.nCopies(edgeIds.size(), "?"));
        String sql = """
            SELECT ev.*, f.rel_path
            FROM evidence ev
            JOIN files f ON f.id = ev.file_id
            WHERE ev.edge_id IN (""" + placeholders + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            for (Long id : edgeIds) ps.setLong(i++, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    EvidenceDto dto = new EvidenceDto();
                    dto.id = rs.getLong("id");
                    dto.edgeId = rs.getLong("edge_id");
                    dto.fileId = rs.getLong("file_id");
                    dto.file = rs.getString("rel_path");
                    dto.line = rs.getInt("line");
                    dto.snippet = rs.getString("snippet");
                    map.computeIfAbsent(dto.edgeId, k -> new ArrayList<>()).add(dto);
                }
            }
        }
        return map;
    }

    private NodeDto mapNode(ResultSet rs) throws SQLException {
        NodeDto n = new NodeDto();
        n.id = rs.getLong("id");
        long rid = rs.getLong("repo_id");
        n.repoId = rs.wasNull() ? null : rid;
        n.repoName = rs.getString("repo_name");
        n.kind = rs.getString("kind");
        n.key = rs.getString("key");
        n.name = rs.getString("name");
        n.attrs = fromJsonMap(rs.getString("attrs_json"));
        long fid = rs.getLong("file_id");
        n.fileId = rs.wasNull() ? null : fid;
        n.filePath = rs.getString("file_path");
        int ln = rs.getInt("line");
        n.line = rs.wasNull() ? null : ln;
        n.collapsed = "METHOD".equals(n.kind);
        return n;
    }

    private static String toFtsQuery(String raw) {
        String cleaned = raw.replaceAll("[^a-zA-Z0-9_./:-]", " ").trim();
        if (cleaned.isEmpty()) return "\"\"";
        String[] tokens = cleaned.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.length; i++) {
            if (i > 0) sb.append(" AND ");
            sb.append("\"").append(tokens[i]).append("\"*");
        }
        return sb.toString();
    }

    private static String toJson(Object obj) {
        if (obj == null) return "{}";
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static Map<String, Object> fromJsonMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }
}
