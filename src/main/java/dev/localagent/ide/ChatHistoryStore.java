package dev.localagent.ide;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;
import com.intellij.openapi.project.Project;
import dev.localagent.core.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-project chat session: the conversation and the Ask/Agent mode survive closing the tool window
 * and restarting the IDE. Stored in the project's workspace file (.idea/workspace.xml), which is not
 * shared through version control.
 */
@Service(Service.Level.PROJECT)
@State(name = "LocalCodingAgentChat", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class ChatHistoryStore implements PersistentStateComponent<ChatHistoryStore.State> {
    /** Keep the stored file small: long tool output is cut and only the latest messages are kept. */
    static final int MAX_MESSAGES = 200;
    static final int MAX_TOOL_CHARS = 2000;

    public static final class State {
        public String historyJson = "";
        public String mode = null;
        public boolean hadAskTurns = false;
    }

    private State state = new State();

    public static ChatHistoryStore getInstance(Project project) {
        return project.getService(ChatHistoryStore.class);
    }

    @Override
    public State getState() {
        return state;
    }

    @Override
    public void loadState(State s) {
        this.state = s;
    }

    public synchronized void save(List<Map<String, Object>> history, boolean hadAskTurns) {
        int from = Math.max(0, history.size() - MAX_MESSAGES);
        // start at a user message so a tool result is never kept without the call that produced it
        while (from > 0 && from < history.size() && !"user".equals(history.get(from).get("role"))) from++;
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> m : history.subList(from, history.size())) {
            String c = Json.str(m, "content");
            if (m.containsKey("images")) { // screenshots are not saved; their text and descriptions are
                m = new LinkedHashMap<>(m);
                m.remove("images");
            }
            if ("tool".equals(m.get("role")) && c != null && c.length() > MAX_TOOL_CHARS) {
                Map<String, Object> copy = new LinkedHashMap<>(m);
                copy.put("content", c.substring(0, MAX_TOOL_CHARS) + "\n...(shortened when the chat was saved)");
                m = copy;
            }
            out.add(m);
        }
        state.historyJson = Json.stringify(out);
        state.hadAskTurns = hadAskTurns;
    }

    public synchronized List<Map<String, Object>> load() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (state.historyJson == null || state.historyJson.isBlank()) return out;
        try {
            for (Object o : Json.asList(Json.parse(state.historyJson))) {
                Map<String, Object> m = Json.asObj(o);
                if (m != null) out.add(m);
            }
        } catch (RuntimeException e) {
            // corrupt or from an incompatible version: start fresh
            out.clear();
        }
        return out;
    }

    public synchronized void clear() {
        state.historyJson = "";
        state.hadAskTurns = false;
    }

    public void setMode(String mode) {
        state.mode = mode;
    }

    public String mode() {
        return state.mode;
    }

    public boolean hadAskTurns() {
        return state.hadAskTurns;
    }
}
