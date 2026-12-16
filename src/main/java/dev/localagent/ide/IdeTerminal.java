package dev.localagent.ide;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import dev.localagent.core.Agent;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs agent commands in the IDE's own Terminal tool window (a new tab per command).
 *
 * Uses reflection on purpose: the Terminal plugin's classes differ between IDE versions, and a direct
 * reference that does not resolve would break the whole chat panel. Any failure here just makes the
 * agent fall back to running the command inside the chat card.
 */
public final class IdeTerminal implements Agent.Terminal {
    private final Project project;

    public IdeTerminal(Project project) {
        this.project = project;
    }

    @Override
    public void run(String command) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ApplicationManager.getApplication().invokeAndWait(() -> {
            try {
                Class<?> mgrCls = Class.forName("org.jetbrains.plugins.terminal.TerminalToolWindowManager");
                Object mgr = mgrCls.getMethod("getInstance", Project.class).invoke(null, project);
                Object widget = mgrCls.getMethod("createLocalShellWidget", String.class, String.class)
                        .invoke(mgr, project.getBasePath(), "Local Coding Agent");
                widget.getClass().getMethod("executeCommand", String.class).invoke(widget, command);
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        if (failure.get() != null) throw new Exception(failure.get());
    }
}
