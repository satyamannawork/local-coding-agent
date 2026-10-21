package dev.localagent.ide;

import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ide.BrowserUtil;
import dev.localagent.core.OllamaClient;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Menu / Find Action entries. Each nested class is registered in plugin.xml. */
public final class AgentActions {
    private AgentActions() {}

    static void toast(Project project, String message, NotificationType type) {
        NotificationGroupManager.getInstance().getNotificationGroup(ChatPanel.TOOL_WINDOW_ID)
                .createNotification("Local Coding Agent", message, type).notify(project);
    }

    /** Opens the tool window (creating the panel on first use) and runs {@code fn} with it. */
    static void withPanel(Project project, Consumer<ChatPanel> fn) {
        ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(ChatPanel.TOOL_WINDOW_ID);
        if (tw == null) return;
        tw.show(() -> {
            ChatPanel p = project.getUserData(ChatPanel.KEY);
            if (p != null) fn.accept(p);
            else toast(project, "The embedded browser (JCEF) is not available in this IDE runtime.", NotificationType.ERROR);
        });
    }

    abstract static class Base extends AnAction implements DumbAware {
        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.BGT;
        }

        @Override
        public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabledAndVisible(e.getProject() != null);
        }
    }

    // ------------------------------------------------------------------ Open / New chat

    public static final class OpenAction extends Base {
        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project != null) withPanel(project, p -> { });
        }
    }

    public static final class NewChatAction extends Base {
        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project != null) withPanel(project, ChatPanel::newChat);
        }
    }

    // ------------------------------------------------------------------ Select model

    public static final class SelectModelAction extends Base {
        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null) return;
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                List<String> models;
                try {
                    models = OllamaClient.listModels(AgentSettings.getInstance().getState().ollamaUrl);
                } catch (Exception ex) {
                    ApplicationManager.getApplication().invokeLater(() -> toast(project,
                            "Could not list models from Ollama: " + ex.getMessage(), NotificationType.ERROR));
                    return;
                }
                ApplicationManager.getApplication().invokeLater(() ->
                        JBPopupFactory.getInstance()
                                .createPopupChooserBuilder(models)
                                .setTitle("Select Ollama Model")
                                .setItemChosenCallback(m -> withPanel(project, p -> p.setModel(m)))
                                .createPopup()
                                .showCenteredInCurrentWindow(project));
            });
        }
    }

    // ------------------------------------------------------------------ Optimize & generate tests

    public static final class OptimizeAndTestAction extends Base {
        @Override
        public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabledAndVisible(e.getProject() != null && e.getData(CommonDataKeys.EDITOR) != null);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            if (project == null || editor == null) return;
            String prompt = "Optimize the active file: improve readability, performance and correctness without changing its external "
                    + "behaviour. Use small, precise edit_file changes (never rewrite the whole file). Then create a unit test file for it "
                    + "in the project's usual test location using the test framework the project already uses. "
                    + "Finish with a short explanation of what you changed and why.";
            withPanel(project, p -> p.submitPrompt(prompt, "agent", true));
        }
    }

    // ------------------------------------------------------------------ Raise PR

    public static final class RaisePrAction extends Base {
        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || project.getBasePath() == null) return;
            Path cwd = Path.of(project.getBasePath());

            String commit = Messages.showInputDialog(project, "Commit message", "Raise Pull Request", null,
                    "", null);
            if (commit == null || commit.isBlank()) return;
            String branch = Messages.showInputDialog(project, "Branch name for this change", "Raise Pull Request", null,
                    "agent/" + slugify(commit), null);
            if (branch == null || branch.isBlank()) return;
            String title = Messages.showInputDialog(project, "Pull request title", "Raise Pull Request", null, commit, null);
            if (title == null || title.isBlank()) return;
            String body = Messages.showInputDialog(project, "Pull request description (optional)", "Raise Pull Request", null,
                    "Generated by Local Coding Agent.", null);
            if (body == null) body = "Generated by Local Coding Agent.";
            final String fBranch = branch.trim();
            final String fBody = body;

            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                try {
                    git(cwd, "git", "rev-parse", "--is-inside-work-tree");
                } catch (Exception ex) {
                    toast(project, "This project is not a git repository.", NotificationType.ERROR);
                    return;
                }
                try {
                    git(cwd, "gh", "--version");
                } catch (Exception ex) {
                    toast(project, "The gh CLI was not found on PATH. Install it and run `gh auth login` first.", NotificationType.ERROR);
                    return;
                }
                try {
                    if (git(cwd, "git", "status", "--porcelain").isBlank()) {
                        toast(project, "No changes to commit - the working tree is clean.", NotificationType.INFORMATION);
                        return;
                    }
                    git(cwd, "git", "checkout", "-B", fBranch);
                    git(cwd, "git", "add", "-A");
                    git(cwd, "git", "commit", "-m", commit);
                    git(cwd, "git", "push", "-u", "origin", fBranch);
                    String out = git(cwd, "gh", "pr", "create", "--title", title, "--body", fBody);
                    Matcher m = Pattern.compile("https://github\\.com/\\S+").matcher(out);
                    if (m.find()) {
                        String url = m.group();
                        toast(project, "Pull request created: " + url, NotificationType.INFORMATION);
                        ApplicationManager.getApplication().invokeLater(() -> BrowserUtil.browse(url));
                    } else {
                        toast(project, "PR command completed.\n" + out, NotificationType.INFORMATION);
                    }
                } catch (Exception ex) {
                    toast(project, ex.getMessage(), NotificationType.ERROR);
                }
            });
        }

        private static String slugify(String text) {
            String s = text.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
            if (s.length() > 50) s = s.substring(0, 50);
            return s.isEmpty() ? "update" : s;
        }

        /** Runs an argv list (no shell, so user text can't inject commands). */
        private static String git(Path cwd, String... argv) throws IOException, InterruptedException {
            List<String> cmd = new ArrayList<>(List.of(argv));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
            Process proc = pb.start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!proc.waitFor(120, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("\"" + String.join(" ", cmd) + "\" timed out");
            }
            if (proc.exitValue() != 0) throw new IOException("\"" + String.join(" ", cmd) + "\" failed: " + out);
            return out;
        }
    }
}
