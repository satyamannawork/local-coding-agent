package dev.localagent.core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Starts shell commands in the project root with live output, a timeout and an output cap. */
public final class CommandRunner {
    private CommandRunner() {}

    public static final int MAX_OUTPUT_CHARS = 8000;

    /** A started process whose output is collected on a daemon thread. */
    public static final class Run {
        public final Process proc;
        private final StringBuilder out = new StringBuilder();
        private final Thread reader;

        Run(Process proc, Consumer<String> live) {
            this.proc = proc;
            this.reader = new Thread(() -> {
                long lastPush = 0;
                try (InputStream in = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        synchronized (out) {
                            out.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                            if (out.length() > MAX_OUTPUT_CHARS * 4) out.delete(0, out.length() - MAX_OUTPUT_CHARS * 2);
                        }
                        long now = System.currentTimeMillis();
                        if (live != null && now - lastPush > 200) {
                            lastPush = now;
                            live.accept(snapshot());
                        }
                    }
                } catch (IOException ignored) {
                    // process destroyed
                }
                if (live != null) live.accept(snapshot());
            }, "lca-cmd-reader");
            reader.setDaemon(true);
            reader.start();
        }

        /** Output so far, cleaned and capped to the last MAX_OUTPUT_CHARS. */
        public String snapshot() {
            String text;
            synchronized (out) {
                text = out.toString();
            }
            // interactive shells without a TTY print harmless job-control warnings; hide them
            text = text.replaceAll("(?m)^.*(cannot set terminal process group|no job control in this shell).*\\R?", "");
            if (text.length() > MAX_OUTPUT_CHARS) {
                text = "...(truncated)...\n" + text.substring(text.length() - MAX_OUTPUT_CHARS);
            }
            return text;
        }

        /** @return true if the process exited within the time limit (output is complete then). */
        public boolean waitFor(int seconds) throws InterruptedException {
            boolean done = proc.waitFor(seconds, TimeUnit.SECONDS);
            if (done) reader.join(1500);
            return done;
        }

        public void kill() {
            proc.destroyForcibly();
        }
    }

    public static Run start(String command, Path cwd, Consumer<String> live) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        ProcessBuilder pb;
        if (windows) {
            pb = new ProcessBuilder("cmd.exe", "/c", command);
        } else {
            // IDEs started from the Dock/Finder/launcher do not inherit the PATH from your shell
            // profile (Homebrew, SDKMAN, nvm...). Run through the user's own login+interactive
            // shell so `mvn`, `node`, `java` etc. resolve exactly as they do in the IDE terminal.
            String shell = System.getenv("SHELL");
            String name = shell == null ? "" : new File(shell).getName();
            if (name.equals("zsh") || name.equals("bash") || name.equals("fish")) {
                pb = new ProcessBuilder(shell, "-l", "-i", "-c", command);
            } else {
                pb = new ProcessBuilder("/bin/sh", "-c", command);
            }
            pb.environment().put("TERM", "dumb");
        }
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        pb.redirectInput(ProcessBuilder.Redirect.from(new File(windows ? "NUL" : "/dev/null")));
        return new Run(pb.start(), live);
    }
}
