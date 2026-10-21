package dev.localagent.ide;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import dev.localagent.core.FsWorkspace;
import dev.localagent.core.ToolException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Workspace that goes through the IDE's Documents when a file is open (so unsaved editor changes
 * are what the agent sees, edits are single minimal replacements that keep the caret and show up
 * in the editor's own undo history) and falls back to plain disk I/O otherwise.
 */
public final class IdeWorkspace extends FsWorkspace {
    private final Project project;

    public IdeWorkspace(Project project, Path root) {
        super(root);
        this.project = project;
    }

    private VirtualFile find(Path p) {
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(p);
    }

    @Override
    public String read(String rel) throws ToolException, IOException {
        Path p = resolve(rel);
        VirtualFile vf = find(p);
        if (vf != null && !vf.isDirectory()) {
            String fromDoc = ReadAction.compute(() -> {
                Document d = FileDocumentManager.getInstance().getCachedDocument(vf);
                return d == null ? null : d.getText();
            });
            if (fromDoc != null) return fromDoc;
        }
        return super.read(rel);
    }

    @Override
    public void write(String rel, String content) throws ToolException, IOException {
        Path p = resolve(rel);
        VirtualFile vf = find(p);
        if (vf == null || vf.isDirectory()) {
            // new file
            super.write(rel, content);
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(p);
            return;
        }
        AtomicReference<Exception> failure = new AtomicReference<>();
        ApplicationManager.getApplication().invokeAndWait(() ->
                WriteCommandAction.runWriteCommandAction(project, "Local Coding Agent", null, () -> {
                    try {
                        Document doc = FileDocumentManager.getInstance().getDocument(vf);
                        if (doc == null) {
                            Files.writeString(p, content);
                            vf.refresh(false, false);
                            return;
                        }
                        String cur = doc.getText();
                        String next = content.replace("\r\n", "\n");
                        // replace only the span that actually differs
                        int pre = 0;
                        int max = Math.min(cur.length(), next.length());
                        while (pre < max && cur.charAt(pre) == next.charAt(pre)) pre++;
                        int suf = 0;
                        while (suf < max - pre && cur.charAt(cur.length() - 1 - suf) == next.charAt(next.length() - 1 - suf)) suf++;
                        doc.replaceString(pre, cur.length() - suf, next.substring(pre, next.length() - suf));
                        FileDocumentManager.getInstance().saveDocument(doc);
                    } catch (Exception e) {
                        failure.set(e);
                    }
                }));
        if (failure.get() != null) throw new IOException(failure.get().getMessage(), failure.get());
    }

    @Override
    public void delete(String rel) throws ToolException, IOException {
        Path p = resolve(rel);
        VirtualFile vf = find(p);
        if (vf == null) return;
        AtomicReference<Exception> failure = new AtomicReference<>();
        ApplicationManager.getApplication().invokeAndWait(() ->
                WriteCommandAction.runWriteCommandAction(project, "Local Coding Agent", null, () -> {
                    try {
                        vf.delete(this);
                    } catch (IOException e) {
                        failure.set(e);
                    }
                }));
        if (failure.get() != null) throw new IOException(failure.get().getMessage(), failure.get());
    }
}
