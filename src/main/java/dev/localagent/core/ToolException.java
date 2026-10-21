package dev.localagent.core;

/** A recoverable tool failure. The message is fed back to the model so it can correct itself. */
public class ToolException extends Exception {
    public ToolException(String message) {
        super(message);
    }
}
