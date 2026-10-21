package dev.localagent.ide;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.jcef.JBCefApp;
import org.jetbrains.annotations.NotNull;

import javax.swing.JPanel;
import javax.swing.SwingConstants;
import java.awt.BorderLayout;

/** Creates the right-hand "Local Coding Agent" tool window. */
public final class AgentToolWindowFactory implements ToolWindowFactory, DumbAware {

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        ContentFactory cf = ContentFactory.getInstance();
        if (!JBCefApp.isSupported()) {
            JPanel p = new JPanel(new BorderLayout());
            p.add(new JBLabel("<html><center>The embedded browser (JCEF) is not available in this IDE runtime.<br>"
                    + "Use Help > Find Action > \"Choose Boot Java Runtime for the IDE\" and pick a JetBrains Runtime with JCEF.</center></html>",
                    SwingConstants.CENTER), BorderLayout.CENTER);
            toolWindow.getContentManager().addContent(cf.createContent(p, "", false));
            return;
        }
        ChatPanel panel = new ChatPanel(project, toolWindow.getDisposable());
        project.putUserData(ChatPanel.KEY, panel);
        toolWindow.getContentManager().addContent(cf.createContent(panel.component(), "", false));
    }

    @Override
    public boolean shouldBeAvailable(@NotNull Project project) {
        return true;
    }
}
