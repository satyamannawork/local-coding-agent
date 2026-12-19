package dev.localagent.ide;

import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComponent;
import javax.swing.JPanel;

/** Settings page. */
public final class AgentConfigurable implements Configurable {
    private JBTextField url;
    private JBTextField model;
    private JBTextField keepAlive;
    private JBTextField numCtx;
    private JBTextField visionModel;
    private JBCheckBox disableThinking;
    private JBCheckBox includeActive;
    private ComboBox<String> mode;
    private ComboBox<String> terminal;
    private JPanel panel;

    @Override
    public @Nls String getDisplayName() {
        return "Local Coding Agent";
    }

    @Override
    public @Nullable JComponent createComponent() {
        url = new JBTextField();
        model = new JBTextField();
        keepAlive = new JBTextField();
        numCtx = new JBTextField();
        visionModel = new JBTextField();
        visionModel.getEmptyText().setText("automatic: any installed vision model, e.g. qwen2.5vl:7b");
        disableThinking = new JBCheckBox("Disable thinking mode (much faster with Qwen3; ignored by models without it)");
        includeActive = new JBCheckBox("Attach the active editor file to new messages by default");
        mode = new ComboBox<>(new String[]{"ask", "agent"});
        terminal = new ComboBox<>(new String[]{"background", "always", "never"});
        panel = FormBuilder.createFormBuilder()
                .addLabeledComponent("Ollama URL:", url)
                .addLabeledComponent("Default model:", model)
                .addLabeledComponent("Keep model loaded (keep_alive):", keepAlive)
                .addLabeledComponent("Context window (num_ctx tokens, 0 = Ollama default, often only 4096):", numCtx)
                .addLabeledComponent("Vision model for attached images (used when the chat model cannot see):", visionModel)
                .addLabeledComponent("Start chats in mode:", mode)
                .addLabeledComponent("Run commands in IDE Terminal (background = servers only; always = output not visible to the model):", terminal)
                .addComponent(disableThinking)
                .addComponent(includeActive)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();
        reset();
        return panel;
    }

    private static int parseInt(String s) {
        try {
            return Math.max(0, Integer.parseInt(s.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public boolean isModified() {
        AgentSettings.State s = AgentSettings.getInstance().getState();
        return !url.getText().trim().equals(s.ollamaUrl)
                || !model.getText().trim().equals(s.model)
                || !keepAlive.getText().trim().equals(s.keepAlive)
                || parseInt(numCtx.getText()) != s.numCtx
                || !visionModel.getText().trim().equals(s.visionModel == null ? "" : s.visionModel)
                || disableThinking.isSelected() != s.disableThinking
                || includeActive.isSelected() != s.includeActiveFile
                || !String.valueOf(mode.getSelectedItem()).equals(s.defaultMode)
                || !String.valueOf(terminal.getSelectedItem()).equals(s.terminalMode);
    }

    @Override
    public void apply() {
        AgentSettings.State s = AgentSettings.getInstance().getState();
        s.ollamaUrl = url.getText().trim();
        s.model = model.getText().trim();
        s.keepAlive = keepAlive.getText().trim();
        s.numCtx = parseInt(numCtx.getText());
        s.visionModel = visionModel.getText().trim();
        s.disableThinking = disableThinking.isSelected();
        s.includeActiveFile = includeActive.isSelected();
        s.defaultMode = String.valueOf(mode.getSelectedItem());
        s.terminalMode = String.valueOf(terminal.getSelectedItem());
    }

    @Override
    public void reset() {
        AgentSettings.State s = AgentSettings.getInstance().getState();
        url.setText(s.ollamaUrl);
        model.setText(s.model);
        keepAlive.setText(s.keepAlive);
        numCtx.setText(String.valueOf(s.numCtx));
        visionModel.setText(s.visionModel == null ? "" : s.visionModel);
        disableThinking.setSelected(s.disableThinking);
        includeActive.setSelected(s.includeActiveFile);
        mode.setSelectedItem(s.defaultMode);
        terminal.setSelectedItem(s.terminalMode);
    }

    @Override
    public void disposeUIResources() {
        panel = null;
    }
}
