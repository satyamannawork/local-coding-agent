package dev.localagent.ide;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.jcef.JBCefApp;
import org.jetbrains.annotations.NotNull;

import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.SwingConstants;
import java.awt.BorderLayout;
import java.io.PrintWriter;
import java.io.StringWriter;

/** Creates the right-hand "Local Coding Agent" tool window. */
public final class AgentToolWindowFactory implements ToolWindowFactory, DumbAware {
    private static final Logger LOG = Logger.getInstance(AgentToolWindowFactory.class);

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        ContentFactory cf = ContentFactory.getInstance();
        JComponent content;
        try {
            if (!JBCefApp.isSupported()) {
                JPanel p = new JPanel(new BorderLayout());
                p.add(new JBLabel("<html><center>The embedded browser (JCEF) is not available in this IDE runtime.<br>"
                        + "Use Help > Find Action > \"Choose Boot Java Runtime for the IDE\" and pick a JetBrains Runtime with JCEF.</center></html>",
                        SwingConstants.CENTER), BorderLayout.CENTER);
                content = p;
            } else {
                ChatPanel panel = new ChatPanel(project, toolWindow.getDisposable());
                project.putUserData(ChatPanel.KEY, panel);
                content = panel.component();
            }
        } catch (Throwable t) {
            // Never leave the user with an empty "Nothing to show" panel: show what went wrong.
            LOG.error("Local Coding Agent failed to start", t);
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            JTextArea area = new JTextArea("Local Coding Agent failed to start.\n\n" + sw);
            area.setEditable(false);
            area.setLineWrap(true);
            content = new JBScrollPane(area);
        }
        toolWindow.getContentManager().addContent(cf.createContent(content, "", false));
    }

    @Override
    public boolean shouldBeAvailable(@NotNull Project project) {
        return true;
    }
}
