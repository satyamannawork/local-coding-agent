package dev.localagent.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Plain java.nio implementation of {@link Workspace}. */
public class FsWorkspace implements Workspace {
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
            ".git", ".idea", ".gradle", ".vscode", "node_modules", "build", "out", "target", "dist",
            "__pycache__", ".venv", "venv", ".next", ".dart_tool", "Pods", "DerivedData"));

    private final Path root;

    public FsWorkspace(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    @Override
    public Path root() {
        return root;
    }

    @Override
    public Path resolve(String rel) throws ToolException {
        if (rel == null || rel.trim().isEmpty()) throw new ToolException("path is required");
        String clean = rel.trim().replace('\\', '/');
        Path p;
        try {
            p = Path.of(clean);
        } catch (RuntimeException e) {
            throw new ToolException("Invalid path: " + rel);
        }
        if (p.isAbsolute() || clean.startsWith("/") || clean.matches("^[A-Za-z]:.*")) {
            throw new ToolException("Absolute paths are not allowed: \"" + rel + "\". Use a path relative to the project root.");
        }
        Path abs = root.resolve(p).normalize();
        if (!abs.startsWith(root)) {
            throw new ToolException("Path \"" + rel + "\" resolves outside the project root.");
        }
        // Symlink escape check: the deepest existing ancestor must really live under the root.
        try {
            Path realRoot = root.toRealPath();
            Path probe = abs;
            while (probe != null && !Files.exists(probe)) probe = probe.getParent();
            if (probe != null && !probe.toRealPath().startsWith(realRoot)) {
                throw new ToolException("Path \"" + rel + "\" resolves outside the project root (symlink).");
            }
        } catch (IOException e) {
            throw new ToolException("Cannot validate path: " + e.getMessage());
        }
        return abs;
    }

    private void denyGit(Path abs) throws ToolException {
        Path rel = root.relativize(abs);
        if (rel.getNameCount() > 0 && rel.getName(0).toString().equals(".git")) {
            throw new ToolException("Writing inside .git is not allowed.");
        }
    }

    @Override
    public boolean exists(String rel) throws ToolException {
        return Files.exists(resolve(rel));
    }

    @Override
    public String read(String rel) throws ToolException, IOException {
        Path p = resolve(rel);
        if (!Files.isRegularFile(p)) throw new ToolException("File not found: \"" + rel + "\"");
        byte[] bytes = Files.readAllBytes(p);
        for (int i = 0, n = Math.min(bytes.length, 8000); i < n; i++) {
            if (bytes[i] == 0) throw new ToolException("\"" + rel + "\" looks like a binary file.");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public void write(String rel, String content) throws ToolException, IOException {
        Path p = resolve(rel);
        denyGit(p);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void delete(String rel) throws ToolException, IOException {
        Path p = resolve(rel);
        denyGit(p);
        Files.deleteIfExists(p);
    }

    @Override
    public List<String> listFiles(int max) throws IOException {
        List<String> out = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                if (!dir.equals(root) && SKIP_DIRS.contains(dir.getFileName().toString())) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                if (a.isRegularFile() && !f.getFileName().toString().equals(".DS_Store")) {
                    out.add(root.relativize(f).toString().replace('\\', '/'));
                }
                return out.size() >= max ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path f, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(out);
        return out;
    }
}
