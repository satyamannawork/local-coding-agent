package dev.localagent.ide;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import dev.localagent.core.Agent;
import org.jetbrains.plugins.terminal.ShellTerminalWidget;
import org.jetbrains.plugins.terminal.TerminalToolWindowManager;

import java.util.concurrent.atomic.AtomicReference;

/** Runs agent commands in the IDE's own Terminal tool window (a new tab per command). */
@SuppressWarnings("deprecation")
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
                ShellTerminalWidget widget = TerminalToolWindowManager.getInstance(project)
                        .createLocalShellWidget(project.getBasePath(), "Local Coding Agent");
                widget.executeCommand(command);
            } catch (Throwable t) { // includes LinkageError if the terminal API changed in this IDE version
                failure.set(t);
            }
        });
        if (failure.get() != null) throw new Exception(failure.get());
    }
}
