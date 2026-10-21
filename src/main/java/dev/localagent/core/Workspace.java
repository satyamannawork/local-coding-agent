package dev.localagent.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Everything the agent may touch on disk. All paths are project-relative with '/' separators and
 * are sandboxed to the project root. The IDE supplies an implementation that routes through the
 * editor Documents (so edits land in the IDE undo stack and unsaved changes are respected).
 */
public interface Workspace {
    Path root();

    /** Resolve and validate a project-relative path, or throw if it escapes the root. */
    Path resolve(String relativePath) throws ToolException;

    boolean exists(String relativePath) throws ToolException;

    String read(String relativePath) throws ToolException, IOException;

    /** Write (creating parent directories as needed). */
    void write(String relativePath, String content) throws ToolException, IOException;

    void delete(String relativePath) throws ToolException, IOException;

    List<String> listFiles(int max) throws IOException;
}
