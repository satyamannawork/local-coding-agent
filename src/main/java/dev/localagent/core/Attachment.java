package dev.localagent.core;

/** One piece of a file the user attached to a message: extracted text, or an image for a vision model. */
public final class Attachment {
    public enum Kind { TEXT, IMAGE }

    public final String name;
    public final Kind kind;
    /** TEXT: the extracted text. IMAGE: null. */
    public final String text;
    /** IMAGE: base64 PNG/JPEG, ready for Ollama's "images" field. TEXT: null. */
    public final String imageBase64;

    private Attachment(String name, Kind kind, String text, String imageBase64) {
        this.name = name;
        this.kind = kind;
        this.text = text;
        this.imageBase64 = imageBase64;
    }

    public static Attachment text(String name, String text) {
        return new Attachment(name, Kind.TEXT, text, null);
    }

    public static Attachment image(String name, String base64) {
        return new Attachment(name, Kind.IMAGE, null, base64);
    }
}
