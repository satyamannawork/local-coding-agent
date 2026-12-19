package dev.localagent.core;

/** Snapshot of the user-configurable settings, read fresh at the start of every turn. */
public final class Config {
    public final String ollamaUrl;
    public final String keepAlive;
    /** 0 = leave Ollama's default */
    public final int numCtx;
    /** Send think:false (big speed-up for Qwen3 thinking models). Retried without if unsupported. */
    public final boolean disableThinking;

    /** "background" (servers only, default) | "always" | "never": run commands in the IDE Terminal tab. */
    public final String terminalMode;

    /** Model that reads attached images when the chat model cannot ("" = pick an installed vision model). */
    public final String visionModel;

    public Config(String ollamaUrl, String keepAlive, int numCtx, boolean disableThinking) {
        this(ollamaUrl, keepAlive, numCtx, disableThinking, "never");
    }

    public Config(String ollamaUrl, String keepAlive, int numCtx, boolean disableThinking, String terminalMode) {
        this(ollamaUrl, keepAlive, numCtx, disableThinking, terminalMode, "");
    }

    public Config(String ollamaUrl, String keepAlive, int numCtx, boolean disableThinking, String terminalMode, String visionModel) {
        this.visionModel = visionModel == null ? "" : visionModel.trim();
        this.terminalMode = terminalMode == null ? "never" : terminalMode;
        this.ollamaUrl = ollamaUrl;
        this.keepAlive = keepAlive;
        this.numCtx = numCtx;
        this.disableThinking = disableThinking;
    }
}
