package com.peoplemind.ai.knowledge;

import java.util.Locale;
import java.util.Optional;

/** Accepted document formats. Everything else is rejected at upload. */
public enum DocType {
    PDF("application/pdf", "pdf"),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
    MARKDOWN("text/markdown", "md", "markdown"),
    TEXT("text/plain", "txt");

    private final String mimeType;
    private final String[] extensions;

    DocType(String mimeType, String... extensions) {
        this.mimeType = mimeType;
        this.extensions = extensions;
    }

    public String mimeType() {
        return mimeType;
    }

    public static Optional<DocType> fromExtension(String filename) {
        if (filename == null) {
            return Optional.empty();
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return Optional.empty();
        }
        String ext = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (DocType t : values()) {
            for (String e : t.extensions) {
                if (e.equals(ext)) {
                    return Optional.of(t);
                }
            }
        }
        return Optional.empty();
    }

    public static Optional<DocType> fromMime(String mime) {
        for (DocType t : values()) {
            if (t.mimeType.equals(mime)) {
                return Optional.of(t);
            }
        }
        return Optional.empty();
    }
}
