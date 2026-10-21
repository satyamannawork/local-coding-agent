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

    public Config(String ollamaUrl, String keepAlive, int numCtx, boolean disableThinking) {
        this(ollamaUrl, keepAlive, numCtx, disableThinking, "never");
    }

    public Config(String ollamaUrl, String keepAlive, int numCtx, boolean disableThinking, String terminalMode) {
        this.terminalMode = terminalMode == null ? "never" : terminalMode;
        this.ollamaUrl = ollamaUrl;
        this.keepAlive = keepAlive;
        this.numCtx = numCtx;
        this.disableThinking = disableThinking;
    }
}
