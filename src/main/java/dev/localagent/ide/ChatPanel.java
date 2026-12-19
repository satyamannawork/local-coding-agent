package dev.localagent.ide;

import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.ide.ui.LafManagerListener;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.JBColor;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.ui.jcef.JBCefBrowserBase;
import com.intellij.ui.jcef.JBCefJSQuery;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import dev.localagent.core.Agent;
import dev.localagent.core.Attachment;
import dev.localagent.core.Attachments;
import dev.localagent.core.Json;
import dev.localagent.core.OllamaClient;
import dev.localagent.core.Proposal;

import javax.swing.JComponent;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The chat UI. Hosts the HTML/JS front-end (web/chat.html) in a JCEF browser and bridges it to the
 * {@link Agent}. JS -> Java goes through a JBCefJSQuery; Java -> JS calls window.agentEvent(json).
 */
public final class ChatPanel implements Disposable, Agent.Events {
    public static final Key<ChatPanel> KEY = Key.create("dev.localagent.ChatPanel");
    public static final String TOOL_WINDOW_ID = "Local Coding Agent";

    private final Project project;
    private final JBCefBrowser browser;
    private final Agent agent;
    private final Map<String, Proposal> proposals = new ConcurrentHashMap<>();
    private final ChatHistoryStore store;
    /** Files attached in the composer but not sent yet, by chip id. */
    private final Map<String, Attachments.Parsed> pendingAttachments = new ConcurrentHashMap<>();
    private final AtomicInteger attachSeq = new AtomicInteger();

    private volatile String mode;
    private volatile boolean includeActive;
    private volatile boolean ready;
    private volatile Runnable afterReady;

    public ChatPanel(Project project, Disposable parent) {
        this.project = project;
        AgentSettings.State s = AgentSettings.getInstance().getState();
        this.store = ChatHistoryStore.getInstance(project);
        // keep the mode the user last picked in this project; the settings default is only for a first start
        String saved = store.mode();
        String initial = saved != null ? saved : s.defaultMode;
        this.mode = "agent".equals(initial) ? "agent" : "ask";
        this.includeActive = s.includeActiveFile;

        String base = project.getBasePath() == null ? System.getProperty("user.home") : project.getBasePath();
        this.agent = new Agent(new IdeWorkspace(project, Path.of(base)), () -> AgentSettings.getInstance().toConfig(), this, new IdeTerminal(project));
        agent.restoreHistory(store.load(), store.hadAskTurns());

        this.browser = new JBCefBrowser();
        Disposer.register(this, browser);
        Disposer.register(parent, this);

        JBCefJSQuery query = JBCefJSQuery.create((JBCefBrowserBase) browser);
        query.addHandler(msg -> {
            try {
                handle(msg);
            } catch (RuntimeException e) {
                emit(Json.obj("type", "error", "message", "Internal error: " + e));
            }
            return null;
        });

        String html = loadHtml().replace("/*__BRIDGE__*/", "window.__send = function(s){ " + query.inject("s") + " };");
        browser.loadHTML(html);

        ApplicationManager.getApplication().getMessageBus().connect(this)
                .subscribe(LafManagerListener.TOPIC, (LafManagerListener) source -> pushTheme());
    }

    public JComponent component() {
        return browser.getComponent();
    }

    private static String loadHtml() {
        try (InputStream in = ChatPanel.class.getResourceAsStream("/web/chat.html")) {
            if (in == null) throw new IllegalStateException("chat.html missing from plugin resources");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ public API (actions)

    /** Show a prompt as if the user typed it and run it. Waits for the page to be ready if needed. */
    public void submitPrompt(String text, String promptMode, boolean withActiveFile) {
        Runnable go = () -> {
            setModeInternal(promptMode);
            emit(Json.obj("type", "prompt", "text", text, "mode", promptMode));
            ApplicationManager.getApplication().executeOnPooledThread(() -> runTurn(text, promptMode, currentModel(), withActiveFile, List.of()));
        };
        if (ready) go.run();
        else afterReady = go;
    }

    public void newChat() {
        agent.reset();
        store.clear();
        proposals.clear();
        emit(Json.obj("type", "cleared"));
    }

    public void setModel(String model) {
        AgentSettings.getInstance().getState().model = model;
        refreshModels();
    }

    public String currentModel() {
        return AgentSettings.getInstance().getState().model;
    }

    // ------------------------------------------------------------------ JS -> Java

    private void handle(String raw) {
        Map<String, Object> m = Json.asObj(Json.parse(raw));
        String type = Json.str(m, "type");
        if (type == null) return;
        switch (type) {
            case "ready":
                ready = true;
                pushTheme();
                refreshModels();
                pushRestoredChat();
                Runnable r = afterReady;
                afterReady = null;
                if (r != null) r.run();
                break;
            case "send": {
                String text = Json.str(m, "text");
                String sendMode = "agent".equals(Json.str(m, "mode")) ? "agent" : "ask";
                String model = Json.str(m, "model");
                boolean withActive = Json.bool(m, "includeActive", false);
                if (model != null && !model.isEmpty()) AgentSettings.getInstance().getState().model = model;
                setModeInternal(sendMode);
                final String useModel = currentModel();
                List<Attachment> atts = takeAttachments(Json.asList(m.get("attachments")));
                ApplicationManager.getApplication().executeOnPooledThread(() -> runTurn(text, sendMode, useModel, withActive, atts));
                break;
            }
            case "pickFiles":
                pickFiles();
                break;
            case "addAttachment": { // pasted or dropped in the chat page
                String name = Json.str(m, "name");
                String data = Json.str(m, "data");
                ApplicationManager.getApplication().executeOnPooledThread(() -> {
                    try {
                        addAttachment(name == null || name.isBlank() ? pastedName("png") : name, Base64.getDecoder().decode(data == null ? "" : data));
                    } catch (IllegalArgumentException e) {
                        emit(Json.obj("type", "attachmentError", "message", "Could not read the pasted data."));
                    }
                });
                break;
            }
            case "pasteFromIde":
                pasteFromIdeClipboard();
                break;
            case "removeAttachment":
                pendingAttachments.remove(Json.str(m, "id"));
                break;
            case "stop":
                agent.cancel();
                break;
            case "approve":
                agent.resolve(Json.str(m, "id"), true);
                break;
            case "reject":
                agent.resolve(Json.str(m, "id"), false);
                break;
            case "stopCommand":
                agent.stopCommand(Json.str(m, "id"));
                break;
            case "undo": {
                String id = Json.str(m, "id");
                ApplicationManager.getApplication().executeOnPooledThread(() -> {
                    agent.undo(id);
                    saveSession();
                });
                break;
            }
            case "newChat":
                pendingAttachments.clear();
                newChat();
                break;
            case "setModel":
                AgentSettings.getInstance().getState().model = Json.str(m, "model");
                break;
            case "setMode":
                setModeInternal(Json.str(m, "mode"));
                break;
            case "setIncludeActive":
                this.includeActive = Json.bool(m, "value", false);
                break;
            case "refreshModels":
                refreshModels();
                break;
            case "openDiff":
                openDiff(Json.str(m, "id"));
                break;
            case "openFile":
                openFile(Json.str(m, "path"));
                break;
            case "copy":
                CopyPasteManager.getInstance().setContents(new StringSelection(Json.str(m, "text")));
                break;
            default:
                break;
        }
    }

    private void setModeInternal(String m) {
        this.mode = "agent".equals(m) ? "agent" : "ask";
        store.setMode(this.mode);
    }

    private void saveSession() {
        store.save(agent.historySnapshot(), agent.hadAskTurns());
    }

    /** Shows the saved conversation again after the panel was re-created or the IDE restarted. */
    private void pushRestoredChat() {
        List<Object> shown = new ArrayList<>();
        for (Map<String, Object> m : agent.historySnapshot()) {
            String role = Json.str(m, "role");
            String text = Json.str(m, "content");
            if (text == null || text.isBlank()) continue;
            if ("user".equals(role)) {
                if (text.startsWith("(")) continue; // internal notes (undo, nudges)
                if (text.startsWith("Active file: ")) {
                    // drop the attached file content, keep what the user typed
                    int end = text.indexOf("\n```\n\n");
                    if (end >= 0) text = text.substring(end + 6);
                }
                List<Object> names = new ArrayList<>();
                int cut = text.indexOf(Agent.ATTACHMENTS_MARKER);
                if (cut >= 0) {
                    for (String line : text.substring(cut).split("\n")) {
                        if (line.startsWith(Agent.ATTACHMENT_HEADER)) {
                            String n = line.substring(Agent.ATTACHMENT_HEADER.length());
                            int paren = n.indexOf(" (");
                            names.add(paren > 0 ? n.substring(0, paren) : n);
                        }
                    }
                    text = text.substring(0, cut);
                }
                shown.add(Json.obj("role", "user", "text", text, "attachments", names));
            } else if ("assistant".equals(role)) {
                shown.add(Json.obj("role", "assistant", "text", text));
            }
        }
        if (!shown.isEmpty()) emit(Json.obj("type", "restore", "messages", shown));
    }

    private void runTurn(String text, String turnMode, String model, boolean withActive, List<Attachment> attachments) {
        String[] ctx = withActive ? activeFile() : null;
        agent.send(model,
                "agent".equals(turnMode) ? Agent.Mode.AGENT : Agent.Mode.ASK,
                text,
                ctx == null ? null : ctx[0],
                ctx == null ? null : ctx[1],
                attachments);
    }

    // ------------------------------------------------------------------ attachments

    private List<Attachment> takeAttachments(List<Object> ids) {
        List<Attachment> out = new ArrayList<>();
        if (ids == null) return out;
        for (Object id : ids) {
            Attachments.Parsed p = pendingAttachments.remove(String.valueOf(id));
            if (p != null) out.addAll(p.parts);
        }
        return out;
    }

    /** Reads a file into a pending attachment and shows its chip (or why it cannot be attached). Any thread. */
    private void addAttachment(String name, byte[] bytes) {
        try {
            Attachments.Parsed p = Attachments.read(name, bytes);
            String id = "att" + attachSeq.incrementAndGet();
            pendingAttachments.put(id, p);
            emit(Json.obj("type", "attachment", "id", id, "name", name, "summary", p.summary, "thumb", p.thumb));
        } catch (java.io.IOException | RuntimeException e) {
            emit(Json.obj("type", "attachmentError", "message", String.valueOf(e.getMessage())));
        }
    }

    private void addAttachment(File f) {
        try {
            if (f.length() > Attachments.MAX_FILE_BYTES) {
                emit(Json.obj("type", "attachmentError", "message", f.getName() + " is larger than "
                        + (Attachments.MAX_FILE_BYTES / 1024 / 1024) + " MB."));
                return;
            }
            addAttachment(f.getName(), Files.readAllBytes(f.toPath()));
        } catch (java.io.IOException e) {
            emit(Json.obj("type", "attachmentError", "message", "Could not read " + f.getName() + ": " + e.getMessage()));
        }
    }

    private void pickFiles() {
        ApplicationManager.getApplication().invokeLater(() -> {
            FileChooserDescriptor d = new FileChooserDescriptor(true, false, false, false, false, true)
                    .withTitle("Attach Files")
                    .withDescription("Screenshots and images, text or code files, .docx, .pptx or .pdf");
            FileChooser.chooseFiles(d, project, null, files -> {
                List<File> chosen = new ArrayList<>();
                for (VirtualFile vf : files) if (!vf.isDirectory()) chosen.add(new File(vf.getPath()));
                ApplicationManager.getApplication().executeOnPooledThread(() -> chosen.forEach(this::addAttachment));
            });
        });
    }

    /**
     * Fallback for Ctrl+V when the page itself got no file from the clipboard: an image copied from a
     * screenshot tool, or files copied in the file manager, as seen by the IDE.
     */
    private void pasteFromIdeClipboard() {
        ApplicationManager.getApplication().invokeLater(() -> {
            Transferable t = CopyPasteManager.getInstance().getContents();
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                try {
                    if (t != null && t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        @SuppressWarnings("unchecked")
                        List<File> files = (List<File>) t.getTransferData(DataFlavor.javaFileListFlavor);
                        int added = 0;
                        for (File f : files) {
                            if (f.isFile()) {
                                addAttachment(f);
                                added++;
                            }
                        }
                        if (added == 0) emit(Json.obj("type", "attachmentError", "message", "Only files can be attached, not folders."));
                        return;
                    }
                    if (t != null && t.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                        Image img = (Image) t.getTransferData(DataFlavor.imageFlavor);
                        addAttachment(pastedName("png"), png(img));
                        return;
                    }
                } catch (Exception e) {
                    emit(Json.obj("type", "attachmentError", "message", "Could not paste: " + e.getMessage()));
                    return;
                }
                emit(Json.obj("type", "attachmentError", "message", "The clipboard has no image or file to attach."));
            });
        });
    }

    private static String pastedName(String ext) {
        return "pasted-" + LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss")) + "." + ext;
    }

    private static byte[] png(Image img) throws java.io.IOException {
        BufferedImage bi;
        if (img instanceof BufferedImage) {
            bi = (BufferedImage) img;
        } else {
            bi = new BufferedImage(Math.max(1, img.getWidth(null)), Math.max(1, img.getHeight(null)), BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = bi.createGraphics();
            g.drawImage(img, 0, 0, null);
            g.dispose();
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(bi, "png", bos);
        return bos.toByteArray();
    }

    /** {relativePath, content} of the file in the focused editor, or null. */
    private String[] activeFile() {
        AtomicReference<String[]> out = new AtomicReference<>();
        ApplicationManager.getApplication().invokeAndWait(() -> {
            Editor ed = FileEditorManager.getInstance(project).getSelectedTextEditor();
            if (ed == null) return;
            VirtualFile vf = FileDocumentManager.getInstance().getFile(ed.getDocument());
            if (vf == null) return;
            String base = project.getBasePath();
            String path = vf.getPath();
            if (base != null && path.startsWith(base + "/")) path = path.substring(base.length() + 1);
            out.set(new String[]{path, ed.getDocument().getText()});
        });
        return out.get();
    }

    private void refreshModels() {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            AgentSettings.State s = AgentSettings.getInstance().getState();
            List<String> models = new ArrayList<>();
            boolean online = true;
            try {
                models = OllamaClient.listModels(s.ollamaUrl);
            } catch (Exception e) {
                online = false;
            }
            emit(Json.obj("type", ready && !initSent ? "init" : "models",
                    "models", models,
                    "model", s.model,
                    "online", online,
                    "mode", mode,
                    "includeActive", includeActive,
                    "root", project.getName()));
            initSent = true;
        });
    }

    private volatile boolean initSent;

    private void openDiff(String id) {
        Proposal p = proposals.get(id);
        if (p == null || p.before == null || p.after == null) return;
        ApplicationManager.getApplication().invokeLater(() -> {
            FileType ft = FileTypeManager.getInstance().getFileTypeByFileName(p.path);
            DiffContentFactory f = DiffContentFactory.getInstance();
            DiffManager.getInstance().showDiff(project, new SimpleDiffRequest(
                    "Local Coding Agent: " + p.path,
                    f.create(project, p.before, ft),
                    f.create(project, p.after, ft),
                    "Before", "After"));
        });
    }

    private void openFile(String rel) {
        if (rel == null || project.getBasePath() == null) return;
        ApplicationManager.getApplication().invokeLater(() -> {
            VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(project.getBasePath()).resolve(rel).normalize());
            if (vf != null) new OpenFileDescriptor(project, vf).navigate(true);
        });
    }

    // ------------------------------------------------------------------ Java -> JS

    private void emit(Map<String, Object> event) {
        String js = "window.agentEvent && window.agentEvent(" + Json.stringify(event) + ");";
        browser.getCefBrowser().executeJavaScript(js, browser.getCefBrowser().getURL(), 0);
    }

    private static String hex(Color c) {
        return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }

    private void pushTheme() {
        boolean light = JBColor.isBright();
        Color editorBg = EditorColorsManager.getInstance().getGlobalScheme().getDefaultBackground();
        Map<String, Object> t = Json.obj(
                "bg", hex(UIUtil.getPanelBackground()),
                "fg", hex(UIUtil.getLabelForeground()),
                "editor", hex(editorBg),
                "border", hex(JBColor.border()),
                "accent", hex(JBUI.CurrentTheme.Focus.focusColor()),
                "font-size", UIUtil.getLabelFont().getSize() + "px",
                "add-bg", light ? "rgba(60,150,70,.18)" : "rgba(87,150,92,.24)",
                "del-bg", light ? "rgba(210,60,60,.16)" : "rgba(200,70,70,.24)");
        String js = "window.setTheme && window.setTheme(" + Json.stringify(t) + ");";
        browser.getCefBrowser().executeJavaScript(js, browser.getCefBrowser().getURL(), 0);
    }

    private void revealToolWindow() {
        ApplicationManager.getApplication().invokeLater(() -> {
            ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            if (tw != null && !tw.isVisible()) tw.activate(null);
        });
    }

    // ------------------------------------------------------------------ Agent.Events

    @Override
    public void token(String text) {
        emit(Json.obj("type", "token", "text", text));
    }

    @Override
    public void newSegment() {
        emit(Json.obj("type", "newSegment"));
    }

    @Override
    public void status(String text) {
        emit(Json.obj("type", "status", "text", text));
    }

    @Override
    public void proposal(Proposal p) {
        proposals.put(p.id, p);
        revealToolWindow();
        emit(Json.obj("type", "proposal", "proposal", p.toJson()));
    }

    @Override
    public void proposalState(String id, String state, String detail) {
        emit(Json.obj("type", "proposalState", "id", id, "state", state, "detail", detail));
    }

    @Override
    public void commandOutput(String id, String text) {
        emit(Json.obj("type", "proposalOutput", "id", id, "text", text));
    }

    @Override
    public void error(String message) {
        emit(Json.obj("type", "error", "message", message));
    }

    @Override
    public void done() {
        saveSession();
        emit(Json.obj("type", "done"));
    }

    @Override
    public void dispose() {
        agent.shutdown();
    }
}
