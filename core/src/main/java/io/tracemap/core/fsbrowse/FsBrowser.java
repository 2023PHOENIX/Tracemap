package io.tracemap.core.fsbrowse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Safe directory listing for the repo picker and bounded source snippet reader.
 */
public class FsBrowser {

    public record DirEntry(String name, String path, boolean hasPom, boolean hasGradle, boolean hasGit) {}

    public List<DirEntry> getRoots() {
        List<DirEntry> roots = new ArrayList<>();
        String home = System.getProperty("user.home");
        if (home != null) {
            Path hp = Path.of(home).toAbsolutePath().normalize();
            if (Files.isDirectory(hp)) {
                roots.add(inspectDir("Home", hp));
            }
        }
        for (Path root : FileSystems.getDefault().getRootDirectories()) {
            if (Files.isDirectory(root)) {
                roots.add(inspectDir(root.toString(), root));
            }
        }
        return roots;
    }

    public List<DirEntry> listDirectories(String rawPath) throws IOException {
        Path dir = (rawPath == null || rawPath.isBlank())
            ? Path.of(System.getProperty("user.home", "/"))
            : Path.of(rawPath);
        dir = dir.toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("Not a directory: " + dir);
        }

        List<DirEntry> entries = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isDirectory)
                .filter(p -> !p.getFileName().toString().startsWith("."))
                .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                .limit(500)
                .forEach(p -> entries.add(inspectDir(p.getFileName().toString(), p)));
        }
        return entries;
    }

    public Map<String, Object> readSourceSnippet(Path repoRoot, String relPath, int targetLine, int context) throws IOException {
        Path normalizedRoot = repoRoot.toAbsolutePath().normalize().toRealPath();
        Path target = normalizedRoot.resolve(relPath).normalize();
        if (!target.startsWith(normalizedRoot)) {
            throw new SecurityException("Path traversal rejected: " + relPath);
        }
        if (!Files.isRegularFile(target)) {
            throw new NoSuchFileException("File not found: " + relPath);
        }
        Path realTarget = target.toRealPath();
        if (!realTarget.startsWith(normalizedRoot)) {
            throw new SecurityException("Symlink escape rejected: " + relPath);
        }

        List<String> lines = Files.readAllLines(realTarget, StandardCharsets.UTF_8);
        int start = Math.max(1, targetLine - context);
        int end = Math.min(lines.size(), targetLine + context);
        List<Map<String, Object>> snippet = new ArrayList<>();
        for (int i = start; i <= end; i++) {
            snippet.add(Map.of("line", i, "text", lines.get(i - 1)));
        }
        return Map.of(
            "file", relPath,
            "targetLine", targetLine,
            "startLine", start,
            "endLine", end,
            "lines", snippet
        );
    }

    private DirEntry inspectDir(String name, Path p) {
        boolean pom = Files.exists(p.resolve("pom.xml"));
        boolean gradle = Files.exists(p.resolve("build.gradle")) || Files.exists(p.resolve("build.gradle.kts"));
        boolean git = Files.isDirectory(p.resolve(".git"));
        return new DirEntry(name, p.toString(), pom, gradle, git);
    }
}
