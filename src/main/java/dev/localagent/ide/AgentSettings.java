package dev.localagent.ide;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import dev.localagent.core.Config;

/** Application-level persisted settings (Settings > Tools > Local Coding Agent). */
@Service(Service.Level.APP)
@State(name = "LocalCodingAgentSettings", storages = @Storage("localCodingAgent.xml"))
public final class AgentSettings implements PersistentStateComponent<AgentSettings.State> {

    public static final class State {
        public String ollamaUrl = "http://127.0.0.1:11434";
        public String model = "qwen3:14b";
        public String keepAlive = "30m";
        public int numCtx = 16384;
        public boolean disableThinking = true;
        public boolean includeActiveFile = true;
        public String defaultMode = "ask";
        /** background = only servers/watchers go to the IDE Terminal; always; never */
        public String terminalMode = "background";
        /** Reads attached images when the chat model cannot; "" = use any installed vision model. */
        public String visionModel = "";
    }

    private State state = new State();

    public static AgentSettings getInstance() {
        return ApplicationManager.getApplication().getService(AgentSettings.class);
    }

    @Override
    public State getState() {
        return state;
    }

    @Override
    public void loadState(State s) {
        this.state = s;
    }

    public Config toConfig() {
        return new Config(state.ollamaUrl, state.keepAlive, state.numCtx, state.disableThinking, state.terminalMode, state.visionModel);
    }
}
