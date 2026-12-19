package dev.localagent.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The chat + tool-calling loop. IDE independent: talks to Ollama, executes tools against a
 * {@link Workspace}, and reports everything through {@link Events}.
 *
 * Ask mode  = read-only tools (list_workspace_files, read_file).
 * Agent mode = adds edit_file, create_file and run_command; each one is gated by user approval,
 *              and file changes can be undone afterwards.
 */
public final class Agent {
    public enum Mode { ASK, AGENT }

    public interface Events {
        void token(String text);
        /** The assistant finished a text segment because it is about to call tools. */
        void newSegment();
        void status(String text);
        void proposal(Proposal p);
        /** state: running | background | stopped | applied | rejected | undone | undoFailed | failed | ran */
        void proposalState(String id, String state, String detail);
        /** Live output of a running command (full snapshot, replaces the previous one). */
        void commandOutput(String id, String text);
        void error(String message);
        void done();
    }

    /** Sends a command to the IDE's own Terminal tool window. May throw if unavailable (we then fall back). */
    public interface Terminal {
        void run(String command) throws Exception;
    }

    static final int MAX_TOOL_HOPS = 50;
    /** Times per turn the model is pushed to actually call a tool it only announced ("Let me check X:"). */
    static final int MAX_NUDGES = 2;
    /** Tool results older than the last few messages are shortened to this many chars. */
    static final int OLD_TOOL_RESULT_CHARS = 1500;
    static final int KEEP_RECENT_MESSAGES = 8;
    /** Assumed context (tokens) when num_ctx is 0 and Ollama picks its own, usually small, default. */
    static final int OLLAMA_DEFAULT_CTX = 4096;
    /** Separates what the user typed from the attached files in a user message (also used to show it again). */
    public static final String ATTACHMENTS_MARKER = "\n\n[Attachments]\n";
    public static final String ATTACHMENT_HEADER = "### Attachment: ";
    /** All text attachments of one message together; keeps a big log or document from flooding the context. */
    static final int MAX_ATTACHMENT_CHARS_TOTAL = 30_000;
    static final String DESCRIBE_PROMPT = "You are the eyes of a coding assistant that cannot see images. Describe this image so it can act "
            + "on it without seeing it.\n"
            + "1. Transcribe ALL visible text exactly: error messages, stack traces, code, logs, file names, paths, UI labels, "
            + "terminal output. Put code, logs and terminal output in fenced code blocks.\n"
            + "2. Then describe briefly what the image shows (which app or screen, layout) and anything that looks wrong: "
            + "highlighted errors, red underlines, warnings, failed states.\n"
            + "Do not guess text you cannot read; say it is unreadable.";
    static final String NUDGE = "(Continue: you described your next step but did not call a tool. "
            + "Call the tool now instead of describing it. If you are finished, give your final summary.)";
    static final int MAX_CONTEXT_CHARS = 20000;
    static final int MAX_READ_CHARS = 40000;
    static final int MAX_LIST_FILES = 500;
    static final int PREVIEW_MAX_LINES = 80;
    static final int COMMAND_TIMEOUT_SECONDS = 120;

    private static final class UndoEntry {
        final Proposal.Kind kind;
        final String path;
        final String before;
        final String after;

        UndoEntry(Proposal p) {
            this.kind = p.kind;
            this.path = p.path;
            this.before = p.before;
            this.after = p.after;
        }
    }

    private final Workspace ws;
    private final Supplier<Config> config;
    private final Events ev;
    private final Terminal terminal;

    private final List<Map<String, Object>> history = new ArrayList<>();
    private final Map<String, CompletableFuture<Boolean>> pending = new ConcurrentHashMap<>();
    private final Map<String, UndoEntry> undoLog = new ConcurrentHashMap<>();
    private final Set<String> thinkUnsupported = new HashSet<>();
    private final Map<String, Set<String>> capabilityCache = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<InputStream> stream = new AtomicReference<>();
    private final AtomicReference<Process> process = new AtomicReference<>();
    private final Map<String, CommandRunner.Run> commands = new ConcurrentHashMap<>();
    private final Set<String> stoppedByUser = ConcurrentHashMap.newKeySet();
    private volatile boolean cancelled;
    /** Set once an Ask-mode turn happened, so Agent mode can tell the model its earlier refusals no longer apply. */
    private volatile boolean askTurnsSeen;
    private volatile Mode lastMode;
    private volatile boolean lastBodyTrimmed;
    /** How long a background command is watched before control returns to the model. */
    static volatile int backgroundWaitSeconds = 20;

    public Agent(Workspace ws, Supplier<Config> config, Events events) {
        this(ws, config, events, null);
    }

    public Agent(Workspace ws, Supplier<Config> config, Events events, Terminal terminal) {
        this.ws = ws;
        this.config = config;
        this.ev = events;
        this.terminal = terminal;
    }

    public boolean isRunning() {
        return running.get();
    }

    // ------------------------------------------------------------------ public controls

    /** Runs one user turn (possibly many model/tool hops). Blocking; call from a background thread. */
    public void send(String model, Mode mode, String userText, String ctxPath, String ctxContent) {
        send(model, mode, userText, ctxPath, ctxContent, List.of());
    }

    /** Same, with files the user attached or pasted (screenshots, documents, text). */
    public void send(String model, Mode mode, String userText, String ctxPath, String ctxContent, List<Attachment> attachments) {
        if (!running.compareAndSet(false, true)) {
            ev.error("Already working on a previous message. Press Stop first.");
            return;
        }
        cancelled = false;
        try {
            if (mode == Mode.ASK) askTurnsSeen = true;
            else if (lastMode == Mode.ASK) askTurnsSeen = true;
            lastMode = mode;
            StringBuilder content = new StringBuilder();
            if (ctxPath != null && ctxContent != null) {
                String c = ctxContent.length() > MAX_CONTEXT_CHARS
                        ? ctxContent.substring(0, MAX_CONTEXT_CHARS) + "\n...(truncated)"
                        : ctxContent;
                content.append("Active file: ").append(ctxPath).append("\n```\n").append(c).append("\n```\n\n");
            }
            content.append(userText);
            Map<String, Object> userMsg = Json.obj("role", "user", "content", "");
            if (attachments != null && !attachments.isEmpty()) {
                List<Object> images = new ArrayList<>();
                String attached;
                try {
                    attached = prepareAttachments(model, userText, attachments, images);
                } catch (IOException e) {
                    if (cancelled) ev.status("Stopped.");
                    else ev.error(friendly(e));
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ev.status("Stopped.");
                    return;
                }
                if (attached == null) return; // reason already reported
                content.append(attached);
                if (!images.isEmpty()) userMsg.put("images", images);
            }
            userMsg.put("content", content.toString());
            synchronized (history) {
                history.add(userMsg);
            }
            runLoop(model, mode);
        } catch (RuntimeException e) {
            ev.error("Unexpected error: " + e);
        } finally {
            running.set(false);
            ev.done();
        }
    }

    /** Stop button: aborts the stream, kills a running command, rejects every pending approval. */
    public void cancel() {
        cancelled = true;
        InputStream in = stream.get();
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // closing is the cancel signal
            }
        }
        Process p = process.get();
        if (p != null) p.destroyForcibly();
        for (CompletableFuture<Boolean> f : pending.values()) f.complete(false);
    }

    /** Approve (true) or reject (false) a proposal shown in the UI. */
    public void resolve(String id, boolean approve) {
        CompletableFuture<Boolean> f = pending.get(id);
        if (f != null) f.complete(approve);
    }

    /** Stop one running command (foreground or background) from its card. */
    public void stopCommand(String id) {
        CommandRunner.Run r = commands.get(id);
        if (r != null) {
            stoppedByUser.add(id);
            r.kill();
        }
    }

    /** Kill every background process (new chat / IDE closing). */
    public void shutdown() {
        cancel();
        for (String id : commands.keySet()) stopCommand(id);
    }

    /** New chat: forget history and undo log. */
    public void reset() {
        shutdown();
        synchronized (history) {
            history.clear();
        }
        undoLog.clear();
        askTurnsSeen = false;
        lastMode = null;
    }

    /** Copy of the conversation, for saving it between IDE sessions. */
    public List<Map<String, Object>> historySnapshot() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    /** Replace the conversation with a saved one (IDE restart / tool window re-created). */
    public void restoreHistory(List<Map<String, Object>> saved, boolean hadAskTurns) {
        synchronized (history) {
            history.clear();
            if (saved != null) history.addAll(saved);
        }
        askTurnsSeen = hadAskTurns;
    }

    public boolean hadAskTurns() {
        return askTurnsSeen;
    }

    /** Undo a previously applied edit/creation. Safe to call from any thread. */
    public void undo(String id) {
        UndoEntry u = undoLog.get(id);
        if (u == null) {
            ev.proposalState(id, "undoFailed", "Nothing to undo.");
            return;
        }
        try {
            String current = ws.exists(u.path) ? ws.read(u.path) : null;
            if (current == null || !current.equals(u.after)) {
                ev.proposalState(id, "undoFailed",
                        "The file was changed after this edit, so undo was skipped to avoid losing your changes.");
                return;
            }
            if (u.kind == Proposal.Kind.CREATE) ws.delete(u.path);
            else ws.write(u.path, u.before);
            undoLog.remove(id);
            ev.proposalState(id, "undone", "");
            synchronized (history) {
                history.add(Json.obj("role", "user", "content",
                        "(Note: the user undid your last change to " + u.path + ". The file is back to its previous state.)"));
            }
        } catch (ToolException | IOException e) {
            ev.proposalState(id, "undoFailed", String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ attachments

    /**
     * Turns attachments into text for the user message. Images go to the chat model directly when it can see
     * (and still use tools); otherwise a vision model describes each one and the description is sent instead,
     * so a text-only coding model like qwen3-coder can still work from a screenshot.
     * Returns null (after reporting why) when images cannot be handled.
     */
    private String prepareAttachments(String model, String userText, List<Attachment> atts, List<Object> imagesOut)
            throws IOException, InterruptedException {
        Config cfg = config.get();
        boolean hasImages = atts.stream().anyMatch(a -> a.kind == Attachment.Kind.IMAGE);
        boolean direct = false;
        String describer = null;
        if (hasImages) {
            Set<String> caps = capabilities(cfg, model);
            direct = hasVision(caps, model) && (caps == null || caps.contains("tools"));
            if (!direct) {
                describer = pickVisionModel(cfg);
                if (describer == null) {
                    ev.error(model + " cannot read images and no vision model is installed. Install one with "
                            + "`ollama pull qwen2.5vl:7b` (or gemma3), then send again. It is only used to read images: "
                            + "your coding model keeps doing the work. You can pick it in Settings > Tools > Local Coding Agent. "
                            + "Text, document and PDF attachments work without it.");
                    return null;
                }
            }
        }
        StringBuilder sb = new StringBuilder(ATTACHMENTS_MARKER);
        int budget = MAX_ATTACHMENT_CHARS_TOTAL;
        for (Attachment a : atts) {
            if (cancelled) return null;
            if (a.kind == Attachment.Kind.TEXT) {
                String t = a.text == null ? "" : a.text;
                if (t.length() > budget) {
                    t = t.substring(0, Math.max(0, budget)) + "\n...(truncated to fit the context window)";
                }
                budget = Math.max(0, budget - t.length());
                sb.append(ATTACHMENT_HEADER).append(a.name).append("\n````\n").append(t).append("\n````\n\n");
            } else if (direct) {
                imagesOut.add(a.imageBase64);
                sb.append(ATTACHMENT_HEADER).append(a.name).append(" (image ").append(imagesOut.size())
                        .append(" attached to this message)\n\n");
            } else {
                ev.status("Reading " + a.name + " with " + describer);
                String d = describeImage(cfg, describer, a, userText);
                sb.append(ATTACHMENT_HEADER).append(a.name).append(" (image; you cannot see it, this is a description by the vision model ")
                        .append(describer).append(")\n").append(d).append("\n\n");
            }
        }
        return sb.toString().replaceAll("\\s+$", "");
    }

    private Set<String> capabilities(Config cfg, String model) {
        Set<String> c = capabilityCache.get(model);
        if (c != null) return c;
        try {
            c = OllamaClient.capabilities(cfg.ollamaUrl, model);
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (c != null) capabilityCache.put(model, c);
        return c;
    }

    /** Used only when Ollama is too old to report capabilities. */
    static boolean nameLooksVision(String model) {
        return model.toLowerCase(java.util.Locale.ROOT)
                .matches(".*(llava|vision|vl\\b|vl:|-vl|gemma3|minicpm-v|moondream|llama4|mistral-small3).*");
    }

    private static boolean hasVision(Set<String> caps, String model) {
        return caps != null ? caps.contains("vision") : nameLooksVision(model);
    }

    /** The vision model from Settings, or the first installed model that can see; null if there is none. */
    private String pickVisionModel(Config cfg) throws IOException, InterruptedException {
        if (!cfg.visionModel.isEmpty()) return cfg.visionModel;
        for (String m : OllamaClient.listModels(cfg.ollamaUrl)) {
            if (hasVision(capabilities(cfg, m), m)) return m;
        }
        return null;
    }

    private String describeImage(Config cfg, String visionModel, Attachment a, String userText)
            throws IOException, InterruptedException {
        String prompt = DESCRIBE_PROMPT + (userText == null || userText.isBlank() ? ""
                : "\n\nThe user's message about it, for focus: " + userText);
        Map<String, Object> body = Json.obj(
                "model", visionModel,
                "stream", Boolean.TRUE,
                "messages", List.of(Json.obj("role", "user", "content", prompt, "images", List.of(a.imageBase64))));
        if (cfg.keepAlive != null && !cfg.keepAlive.isBlank()) body.put("keep_alive", cfg.keepAlive.trim());
        if (cfg.numCtx > 0) body.put("options", Json.obj("num_ctx", cfg.numCtx));
        OllamaClient.ChatResult r = OllamaClient.chat(cfg.ollamaUrl, body, t -> { }, stream);
        String d = r.content.replaceAll("(?s)<think>.*?</think>", "").trim();
        return d.isEmpty() ? "(the vision model returned no description)" : d;
    }

    // ------------------------------------------------------------------ loop

    private void runLoop(String model, Mode mode) {
        int nudges = 0;
        for (int hop = 0; hop < MAX_TOOL_HOPS; hop++) {
            if (cancelled) {
                ev.status("Stopped.");
                return;
            }
            // keeps the "working" indicator honest while Ollama processes the prompt (can take a while on long chats)
            ev.status(hop == 0 ? "Thinking..." : "Thinking about the next step...");
            OllamaClient.ChatResult r;
            try {
                r = chatOnce(model, mode);
            } catch (IOException e) {
                if (cancelled) ev.status("Stopped.");
                else ev.error(friendly(e));
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ev.status("Stopped.");
                return;
            }

            Map<String, Object> assistant = Json.obj("role", "assistant", "content", r.content);
            if (!r.toolCalls.isEmpty()) assistant.put("tool_calls", r.toolCalls);
            synchronized (history) {
                history.add(assistant);
            }
            if (r.toolCalls.isEmpty()) {
                // Local models often say "Let me check the service directory:" and stop without calling a tool,
                // which leaves the user typing "ok" to keep it going. Push it to make the call instead.
                if (mode == Mode.AGENT && nudges < MAX_NUDGES && !cancelled && announcesNextStep(r.content)) {
                    nudges++;
                    synchronized (history) {
                        history.add(Json.obj("role", "user", "content", NUDGE));
                    }
                    ev.newSegment();
                    continue;
                }
                return;
            }

            ev.newSegment();
            for (Map<String, Object> tc : r.toolCalls) {
                if (cancelled) {
                    ev.status("Stopped.");
                    return;
                }
                Map<String, Object> fn = Json.asObj(tc.get("function"));
                String name = Json.str(fn, "name");
                Map<String, Object> args = parseArgs(fn == null ? null : fn.get("arguments"));
                String result = executeTool(name == null ? "" : name, args, mode);
                synchronized (history) {
                    history.add(Json.obj("role", "tool", "tool_name", name, "content", result));
                }
            }
        }
        ev.error("Stopped after " + MAX_TOOL_HOPS + " tool steps. Send another message to continue.");
    }

    private OllamaClient.ChatResult chatOnce(String model, Mode mode) throws IOException, InterruptedException {
        Config cfg = config.get();
        boolean sendThink = cfg.disableThinking && !thinkUnsupported.contains(model);
        Map<String, Object> body = buildBody(model, mode, cfg, sendThink);
        if (lastBodyTrimmed) {
            ev.status("Conversation is long: older messages were left out to fit the model's context window");
        }
        try {
            return OllamaClient.chat(cfg.ollamaUrl, body, ev::token, stream);
        } catch (OllamaClient.OllamaException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (sendThink && e.status == 400 && msg.contains("think")) {
                thinkUnsupported.add(model);
                return OllamaClient.chat(cfg.ollamaUrl, buildBody(model, mode, cfg, false), ev::token, stream);
            }
            throw e;
        }
    }

    private Map<String, Object> buildBody(String model, Mode mode, Config cfg, boolean sendThink) {
        List<Object> tools = toolDefinitions(mode);
        String sys = systemPrompt(mode, false);
        int ctxTokens = cfg.numCtx > 0 ? cfg.numCtx : OLLAMA_DEFAULT_CTX;
        int fixedChars = sys.length() + Json.stringify(tools).length() + 400;
        List<Map<String, Object>> snapshot = historySnapshot();
        List<Map<String, Object>> fitted = fitHistory(snapshot, ctxTokens, fixedChars);
        boolean trimmed = fitted.size() < snapshot.size();
        fitted = keepLatestImagesOnly(fitted);
        List<Object> messages = new ArrayList<>();
        messages.add(Json.obj("role", "system", "content", trimmed ? systemPrompt(mode, true) : sys));
        messages.addAll(fitted);
        Map<String, Object> body = Json.obj(
                "model", model,
                "messages", messages,
                "stream", Boolean.TRUE,
                "tools", tools);
        lastBodyTrimmed = trimmed;
        if (cfg.keepAlive != null && !cfg.keepAlive.isBlank()) {
            String k = cfg.keepAlive.trim();
            // Ollama accepts a duration string ("30m") or a number of seconds (-1 = forever)
            Object keep = k;
            try {
                keep = Double.valueOf(k);
            } catch (NumberFormatException ignored) {
                // duration string
            }
            body.put("keep_alive", keep);
        }
        if (cfg.numCtx > 0) body.put("options", Json.obj("num_ctx", cfg.numCtx));
        if (sendThink) body.put("think", Boolean.FALSE);
        return body;
    }

    private static int size(Map<String, Object> m) {
        Object c = m.get("content");
        int n = c == null ? 0 : c.toString().length();
        Object tc = m.get("tool_calls");
        if (tc != null) n += Json.stringify(tc).length();
        return n + 20;
    }

    /**
     * Keeps the conversation inside the model's context window. Ollama silently drops the oldest messages
     * when the prompt is too long, which makes the model lose track of the task, so we do it ourselves:
     * old tool output (file contents, command logs) is shortened first, then whole old turns are dropped,
     * always cutting at a user message so tool calls stay paired with their results.
     */
    static List<Map<String, Object>> fitHistory(List<Map<String, Object>> hist, int ctxTokens, int fixedChars) {
        int n = hist.size();
        List<Map<String, Object>> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Map<String, Object> m = hist.get(i);
            if (i < n - KEEP_RECENT_MESSAGES && "tool".equals(m.get("role"))) {
                String c = Json.str(m, "content");
                if (c != null && c.length() > OLD_TOOL_RESULT_CHARS) {
                    Map<String, Object> copy = new LinkedHashMap<>(m);
                    copy.put("content", c.substring(0, OLD_TOOL_RESULT_CHARS)
                            + "\n...(older tool output shortened to save context; call the tool again if you need it)");
                    m = copy;
                }
            }
            out.add(m);
        }
        // ~3 characters per token is a conservative estimate for code
        long budget = (long) ctxTokens * 3 - fixedChars;
        long total = 0;
        for (Map<String, Object> m : out) total += size(m);
        int start = 0;
        while (total > budget) {
            int next = start + 1;
            while (next < out.size() && !"user".equals(out.get(next).get("role"))) next++;
            if (next >= out.size()) break; // never drop the current turn
            for (int k = start; k < next; k++) total -= size(out.get(k));
            start = next;
        }
        return start == 0 ? out : new ArrayList<>(out.subList(start, out.size()));
    }

    /** Images are large: only the most recent message that has them keeps them; older ones keep their text. */
    static List<Map<String, Object>> keepLatestImagesOnly(List<Map<String, Object>> msgs) {
        int last = -1;
        for (int i = 0; i < msgs.size(); i++) if (msgs.get(i).containsKey("images")) last = i;
        List<Map<String, Object>> out = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) {
            Map<String, Object> m = msgs.get(i);
            if (i != last && m.containsKey("images")) {
                m = new LinkedHashMap<>(m);
                m.remove("images");
            }
            out.add(m);
        }
        return out;
    }

    /** True when a reply without tool calls ends by announcing a next step ("Let me check X:", "I'll read Y."). */
    static boolean announcesNextStep(String content) {
        if (content == null) return false;
        String t = content.replaceAll("(?s)<think>.*?</think>", "").trim();
        if (t.isEmpty() || t.endsWith("?")) return false;
        String last = t.substring(t.lastIndexOf('\n') + 1).trim().toLowerCase(java.util.Locale.ROOT);
        if (last.endsWith("```")) return false; // ends with a code block: an answer, not an announcement
        if (last.endsWith(":")) return true;
        return last.length() < 160 && last.matches(
                "^(now,? |next,? |first,? |then,? |ok(ay)?,? )?(let me|let's|i'll|i will|i'm going to|i am going to|i need to)\\b.*");
    }

    private static String friendly(IOException e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof java.net.ConnectException || m.contains("Connection refused")) {
            return "Cannot reach Ollama. Is it running? (start it with `ollama serve`, and check the URL in Settings > Tools > Local Coding Agent)";
        }
        if (e instanceof OllamaClient.OllamaException && ((OllamaClient.OllamaException) e).status == 404) {
            return "Ollama says: " + m + " — the model may not be pulled yet (`ollama pull <model>`).";
        }
        return "Ollama error: " + m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseArgs(Object raw) {
        if (raw instanceof Map) return (Map<String, Object>) raw;
        if (raw instanceof String) {
            try {
                Map<String, Object> m = Json.asObj(Json.parse((String) raw));
                if (m != null) return m;
            } catch (RuntimeException ignored) {
                // fall through
            }
        }
        return new LinkedHashMap<>();
    }

    // ------------------------------------------------------------------ prompts & tool schema

    private String systemPrompt(Mode mode, boolean trimmed) {
        String os = System.getProperty("os.name", "unknown");
        StringBuilder sb = new StringBuilder();
        sb.append("You are Local Coding Agent, a coding assistant running inside a JetBrains IDE on the user's machine (")
                .append(os).append("). The open project is \"").append(ws.root().getFileName()).append("\". ")
                .append("All file paths are relative to the project root and use forward slashes.\n\n")
                .append("Never guess what a file contains: use list_workspace_files and read_file to look first. ")
                .append("Be concise. Put code in fenced markdown blocks.\n");
        if (mode == Mode.ASK) {
            sb.append("\nMODE: ASK (read-only). You can only read the project. You cannot change files or run commands. ")
                    .append("If the user wants changes made, show the code and tell them to switch to Agent mode. ")
                    .append("Earlier messages may have been in Agent mode; you cannot edit now.");
        } else {
            sb.append("\nMODE: AGENT. You can change the project, and the user approves every change.\n")
                    .append("- To change an existing file call edit_file with the SMALLEST unique old_string (a few whole lines including enough surrounding context to be unique) and the replacement new_string. Never resend a whole file. For several changes make several edit_file calls.\n")
                    .append("- ALWAYS read_file first so old_string matches the file exactly, including indentation. If edit_file reports no match or multiple matches, re-read the file and retry with corrected context.\n")
                    .append("- Use create_file only for files that do not exist yet.\n")
                    .append("- Use run_command for builds, tests, installs and git. One command per call, no destructive commands unless clearly needed. If the project has a wrapper script (./mvnw, ./gradlew) in its root, prefer it over a globally installed mvn/gradle. The user must approve each command.\n")
                    .append("- If the user rejects a change, do not retry the same change; ask what they would prefer.\n")
                    .append("- Never answer with code for the user to copy into a file. Make the change yourself: edit_file for existing files, create_file (with a sensible path in the project) for new ones.\n")
                    .append("- Never end a reply by announcing a step (\"Let me check X:\"). Call the tool in the same reply.\n")
                    .append("- Explore only what you need: list files once, read the few files that matter, then make the change.\n")
                    .append("- When you are done, summarise what you changed in a sentence or two.");
            if (askTurnsSeen) {
                sb.append("\n- Earlier messages in this chat were in Ask (read-only) mode. You are now in AGENT mode and DO have ")
                        .append("edit_file, create_file and run_command. Ignore earlier statements that you cannot change files.");
            }
        }
        if (trimmed) {
            sb.append("\n\nThe oldest part of this conversation was left out to fit the context window. ")
                    .append("If you need details from it, re-read the relevant files.");
        }
        return sb.toString();
    }

    private static Map<String, Object> tool(String name, String desc, Map<String, Object> props, String... required) {
        List<Object> req = new ArrayList<>(java.util.Arrays.asList((Object[]) required));
        return Json.obj("type", "function", "function", Json.obj(
                "name", name,
                "description", desc,
                "parameters", Json.obj("type", "object", "properties", props, "required", req)));
    }

    private static Map<String, Object> prop(String desc) {
        return Json.obj("type", "string", "description", desc);
    }

    static List<Object> toolDefinitions(Mode mode) {
        List<Object> tools = new ArrayList<>();
        tools.add(tool("list_workspace_files",
                "List files in the project (build output, .git and dependencies are skipped).", Json.obj()));
        tools.add(tool("read_file", "Read a text file from the project.",
                Json.obj("path", prop("Path relative to the project root")), "path"));
        if (mode == Mode.AGENT) {
            tools.add(tool("edit_file",
                    "Replace one exact occurrence of old_string with new_string in an existing file. old_string must match the file exactly and occur exactly once.",
                    Json.obj("path", prop("Path relative to the project root"),
                            "old_string", prop("Exact text to replace; include enough surrounding lines to be unique"),
                            "new_string", prop("Replacement text (may be empty to delete)")),
                    "path", "old_string", "new_string"));
            tools.add(tool("create_file", "Create a new file. Fails if the file already exists.",
                    Json.obj("path", prop("Path relative to the project root"),
                            "content", prop("Full file content")),
                    "path", "content"));
            tools.add(tool("run_command",
                    "Run a shell command in the project root (build, test, git, etc). Requires user approval. Foreground commands are killed after 2 minutes. "
                            + "For servers and watchers that never exit (spring-boot:run, npm run dev, ng serve...) set background=true: the process keeps running, "
                            + "it is shown in the IDE Terminal tab (or captured, if the terminal is unavailable) and the user can stop it.",
                    Json.obj("command", prop("The shell command"),
                            "background", Json.obj("type", "boolean", "description", "true for long-running servers/watchers")), "command"));
        }
        return tools;
    }

    // ------------------------------------------------------------------ tool execution

    String executeTool(String name, Map<String, Object> args, Mode mode) {
        try {
            switch (name) {
                case "list_workspace_files": {
                    ev.status("Listing project files");
                    List<String> files = ws.listFiles(MAX_LIST_FILES);
                    if (files.isEmpty()) return "(no files)";
                    String s = String.join("\n", files);
                    return files.size() >= MAX_LIST_FILES ? s + "\n...(list truncated at " + MAX_LIST_FILES + " files)" : s;
                }
                case "read_file": {
                    String path = requireStr(args, "path");
                    ev.status("Reading " + path);
                    String text = ws.read(path);
                    return text.length() > MAX_READ_CHARS ? text.substring(0, MAX_READ_CHARS) + "\n...(file truncated)" : text;
                }
                case "edit_file":
                    requireAgent(mode, name);
                    return editFile(args);
                case "create_file":
                    requireAgent(mode, name);
                    return createFile(args);
                case "run_command":
                    requireAgent(mode, name);
                    return runCommand(args);
                default:
                    return "Error: unknown tool \"" + name + "\".";
            }
        } catch (ToolException e) {
            return "Error: " + e.getMessage();
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    private static void requireAgent(Mode mode, String name) throws ToolException {
        if (mode != Mode.AGENT) throw new ToolException(name + " is not available in Ask mode. Tell the user to switch to Agent mode.");
    }

    private static String requireStr(Map<String, Object> args, String key) throws ToolException {
        String v = Json.str(args, key);
        if (v == null) throw new ToolException("Missing required argument: " + key);
        return v;
    }

    private String nextId() {
        return "p" + seq.incrementAndGet();
    }

    private boolean await(Proposal p) {
        CompletableFuture<Boolean> f = new CompletableFuture<>();
        pending.put(p.id, f);
        ev.proposal(p);
        try {
            return !cancelled && f.get();
        } catch (Exception e) {
            return false;
        } finally {
            pending.remove(p.id);
        }
    }

    private static final String REJECTED = "The user rejected this. Do not retry the same thing; ask the user what they would prefer.";

    private String editFile(Map<String, Object> args) throws ToolException, IOException {
        String path = requireStr(args, "path");
        String oldS = requireStr(args, "old_string");
        String newS = requireStr(args, "new_string");
        if (oldS.isEmpty()) throw new ToolException("old_string must not be empty. To make a new file use create_file.");
        if (oldS.equals(newS)) throw new ToolException("old_string and new_string are identical; nothing to change.");

        String text = ws.read(path);
        if (text.contains("\r\n") && !oldS.contains("\r\n")) {
            oldS = oldS.replace("\n", "\r\n");
            newS = newS.replace("\n", "\r\n");
        }
        int idx = text.indexOf(oldS);
        if (idx < 0) {
            throw new ToolException("old_string was not found in " + path
                    + ". It must match the file exactly, including whitespace and indentation. Call read_file and copy the exact text.");
        }
        if (text.indexOf(oldS, idx + oldS.length()) >= 0) {
            throw new ToolException("old_string matches more than once in " + path
                    + ". Include more surrounding lines so it is unique.");
        }
        String after = text.substring(0, idx) + newS + text.substring(idx + oldS.length());

        Proposal p = new Proposal(nextId(), Proposal.Kind.EDIT, path, null, text, after);
        buildEditPreview(p, text, after, idx, oldS.length(), newS.length());

        if (!await(p)) {
            ev.proposalState(p.id, "rejected", "");
            return REJECTED;
        }
        try {
            ws.write(path, after);
        } catch (ToolException | IOException e) {
            ev.proposalState(p.id, "failed", String.valueOf(e.getMessage()));
            return "Error: could not write " + path + ": " + e.getMessage();
        }
        undoLog.put(p.id, new UndoEntry(p));
        ev.proposalState(p.id, "applied", "");
        return "Edit applied to " + path + ".";
    }

    private String createFile(Map<String, Object> args) throws ToolException, IOException {
        String path = requireStr(args, "path");
        String content = requireStr(args, "content");
        if (ws.exists(path)) throw new ToolException(path + " already exists. Use edit_file to change it.");

        Proposal p = new Proposal(nextId(), Proposal.Kind.CREATE, path, null, null, content);
        String[] lines = content.split("\n", -1);
        int n = lines.length;
        if (n > 0 && lines[n - 1].isEmpty()) n--; // trailing newline is not an extra line
        for (int i = 0; i < n && i < PREVIEW_MAX_LINES; i++) p.preview.add("+" + stripCr(lines[i]));
        if (n > PREVIEW_MAX_LINES) p.preview.add(" ... " + (n - PREVIEW_MAX_LINES) + " more lines");
        p.added = n;

        if (!await(p)) {
            ev.proposalState(p.id, "rejected", "");
            return REJECTED;
        }
        try {
            ws.write(path, content);
        } catch (ToolException | IOException e) {
            ev.proposalState(p.id, "failed", String.valueOf(e.getMessage()));
            return "Error: could not create " + path + ": " + e.getMessage();
        }
        undoLog.put(p.id, new UndoEntry(p));
        ev.proposalState(p.id, "applied", "");
        return "Created " + path + ".";
    }

    private String runCommand(Map<String, Object> args) throws ToolException {
        String command = requireStr(args, "command").trim();
        if (command.isEmpty()) throw new ToolException("command is empty");
        boolean background = Json.bool(args, "background", false);
        Proposal p = new Proposal(nextId(), Proposal.Kind.COMMAND, null, command, null, null);
        if (!await(p)) {
            ev.proposalState(p.id, "rejected", "");
            return REJECTED;
        }
        Config cfg = config.get();
        boolean toTerminal = terminal != null
                && ("always".equals(cfg.terminalMode) || ("background".equals(cfg.terminalMode) && background));
        if (toTerminal) {
            try {
                terminal.run(command);
                ev.proposalState(p.id, "terminal", "");
                return "Started in the IDE Terminal tool window (tab \"Local Coding Agent\"). Its output is shown there and is NOT captured, "
                        + "so ask the user if you need to see it. Do not start it again.";
            } catch (Throwable t) {
                // terminal API unavailable in this IDE build: fall back to a captured run below
            }
        }
        ev.proposalState(p.id, "running", "");
        CommandRunner.Run run;
        try {
            run = CommandRunner.start(command, ws.root(), text -> ev.commandOutput(p.id, text));
        } catch (IOException e) {
            ev.proposalState(p.id, "failed", String.valueOf(e.getMessage()));
            return "Error: could not run command: " + e.getMessage();
        }
        commands.put(p.id, run);
        process.set(run.proc);
        try {
            int wait = background ? backgroundWaitSeconds : COMMAND_TIMEOUT_SECONDS;
            boolean finished = run.waitFor(wait);
            if (!finished && background && !cancelled) {
                // leave it running; report the final state whenever it exits
                run.proc.onExit().thenRun(() -> {
                    commands.remove(p.id);
                    boolean stopped = stoppedByUser.remove(p.id);
                    ev.proposalState(p.id, stopped ? "stopped" : "ran",
                            (stopped ? "stopped by user" : "exit code " + run.proc.exitValue()) + "\n" + run.snapshot());
                });
                ev.proposalState(p.id, "background", run.snapshot());
                return "The command is still running in the background after " + wait
                        + "s (expected for a server or watcher). Output so far:\n" + run.snapshot()
                        + "\nThe user can stop it with the Stop button on the command card. Do not start it again.";
            }
            if (!finished) run.kill();
            commands.remove(p.id);
            boolean stopped = stoppedByUser.remove(p.id);
            String status;
            if (cancelled) status = "cancelled";
            else if (stopped) status = "stopped by user";
            else if (!finished) status = "timed out after " + wait + "s and was killed";
            else status = "exit code " + run.proc.exitValue();
            String out = run.snapshot();
            ev.proposalState(p.id, "ran", status + "\n" + out);
            String hint = (!finished && !stopped && !cancelled)
                    ? "\n(If this is a long-running server or watcher, run it again with background=true.)" : "";
            return status + "\n" + out + hint;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            run.kill();
            commands.remove(p.id);
            ev.proposalState(p.id, "failed", "interrupted");
            return "Error: interrupted";
        } finally {
            process.set(null);
        }
    }

    // ------------------------------------------------------------------ diff preview

    private static String stripCr(String s) {
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }

    private static int regionEnd(String t, int pos, int lineStart) {
        if (pos > lineStart && t.charAt(pos - 1) == '\n') return pos - 1;
        int e = t.indexOf('\n', pos);
        return e < 0 ? t.length() : e;
    }

    /** Builds a compact "-removed / +added" preview with two lines of context. */
    static void buildEditPreview(Proposal p, String before, String after, int idx, int oldLen, int newLen) {
        int lineStart = before.lastIndexOf('\n', idx - 1) + 1;
        if (idx == 0) lineStart = 0;
        String bRegion = before.substring(lineStart, regionEnd(before, idx + oldLen, lineStart));
        String aRegion = after.substring(lineStart, regionEnd(after, idx + newLen, lineStart));
        String[] bl = bRegion.split("\n", -1);
        String[] al = aRegion.split("\n", -1);

        int pre = 0;
        while (pre < bl.length && pre < al.length && bl[pre].equals(al[pre])) pre++;
        int suf = 0;
        while (suf < bl.length - pre && suf < al.length - pre
                && bl[bl.length - 1 - suf].equals(al[al.length - 1 - suf])) suf++;

        List<String> ctxBefore = new ArrayList<>();
        String[] priorLines = before.substring(0, lineStart).split("\n", -1);
        // priorLines' last element is "" (text before lineStart ends with \n) unless lineStart == 0
        List<String> all = new ArrayList<>();
        for (int i = 0; i < priorLines.length - (lineStart == 0 ? 1 : 1); i++) all.add(priorLines[i]);
        for (int i = 0; i < pre; i++) all.add(bl[i]);
        for (int i = Math.max(0, all.size() - 2); i < all.size(); i++) ctxBefore.add(all.get(i));

        List<String> ctxAfter = new ArrayList<>();
        for (int i = bl.length - suf; i < bl.length && ctxAfter.size() < 2; i++) ctxAfter.add(bl[i]);
        if (ctxAfter.size() < 2) {
            int restStart = regionEnd(before, idx + oldLen, lineStart) + 1;
            if (restStart <= before.length()) {
                String[] rest = before.substring(Math.min(restStart, before.length())).split("\n", -1);
                for (int i = 0; i < rest.length && ctxAfter.size() < 2; i++) {
                    if (i == rest.length - 1 && rest[i].isEmpty()) break;
                    ctxAfter.add(rest[i]);
                }
            }
        }

        int shown = 0;
        for (String s : ctxBefore) p.preview.add(" " + stripCr(s));
        for (int i = pre; i < bl.length - suf; i++) {
            p.removed++;
            if (shown++ < PREVIEW_MAX_LINES) p.preview.add("-" + stripCr(bl[i]));
        }
        for (int i = pre; i < al.length - suf; i++) {
            p.added++;
            if (shown++ < PREVIEW_MAX_LINES) p.preview.add("+" + stripCr(al[i]));
        }
        if (shown > PREVIEW_MAX_LINES) p.preview.add(" ... " + (shown - PREVIEW_MAX_LINES) + " more changed lines");
        for (String s : ctxAfter) p.preview.add(" " + stripCr(s));
    }
}
