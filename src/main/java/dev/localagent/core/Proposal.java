package dev.localagent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A change or command the agent wants to make, shown to the user for approval. */
public final class Proposal {
    public enum Kind { EDIT, CREATE, COMMAND }

    public final String id;
    public final Kind kind;
    public final String path;      // EDIT / CREATE
    public final String command;   // COMMAND
    public final String before;    // full file text before (EDIT)
    public final String after;     // full file text after (EDIT / CREATE)
    public final List<String> preview = new ArrayList<>(); // lines prefixed with '+', '-' or ' '
    public int added;
    public int removed;

    public Proposal(String id, Kind kind, String path, String command, String before, String after) {
        this.id = id;
        this.kind = kind;
        this.path = path;
        this.command = command;
        this.before = before;
        this.after = after;
    }

    public Map<String, Object> toJson() {
        return Json.obj(
                "id", id,
                "kind", kind.name().toLowerCase(),
                "path", path,
                "command", command,
                "preview", preview,
                "added", added,
                "removed", removed);
    }
}
