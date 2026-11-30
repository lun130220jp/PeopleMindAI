package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.config.StorageProperties;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.tika.detect.DefaultDetector;
import org.apache.tika.detect.Detector;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.parser.ParseContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Upload validation: the format is detected from the bytes (Apache Tika magic + OOXML container
 * detection) and must agree with the file extension. Only PDF, DOCX, Markdown and UTF-8 text are accepted.
 * Macro-enabled or encrypted documents, external OOXML resources, zip bombs and oversize / overlong files
 * are rejected before anything is stored.
 */
@Component
public class UploadValidator {

    static final int MAX_FILENAME = 255;
    private static final Pattern EXTERNAL_REL = Pattern.compile(
            "<Relationship\\b[^>]*TargetMode=\"External\"[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern REL_TYPE = Pattern.compile("Type=\"([^\"]+)\"");

    private final StorageProperties limits;
    private final Detector detector;

    public UploadValidator(StorageProperties limits) {
        this.limits = limits;
        this.detector = new DefaultDetector();
    }

    public record ValidatedFile(DocType type, String safeFilename, String sha256, long size) {
    }

    public ValidatedFile validate(String originalFilename, byte[] content) {
        if (content == null || content.length == 0) {
            throw DocumentRejectedException.invalid("FILE_EMPTY", "The file is empty");
        }
        if (content.length > limits.maxUploadSize().toBytes()) {
            throw new DocumentRejectedException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE",
                    "The file exceeds the maximum upload size");
        }
        String name = safeFilename(originalFilename);
        DocType claimed = DocType.fromExtension(name).orElseThrow(() -> DocumentRejectedException.unsupported(
                "UNSUPPORTED_FILE_TYPE", "Only PDF, DOCX, Markdown and TXT files are accepted"));
        String detected = detect(content);
        switch (claimed) {
            case PDF -> {
                requireDetected(detected, "application/pdf");
                checkPdf(content);
            }
            case DOCX -> {
                if (detected.contains("macroenabled") || detected.equals("application/vnd.ms-word.document.macroenabled.12")) {
                    throw DocumentRejectedException.unsupported("MACRO_NOT_ALLOWED", "Macro-enabled documents are not accepted");
                }
                requireDetected(detected, DocType.DOCX.mimeType());
                checkOoxml(content);
            }
            case MARKDOWN, TEXT -> {
                if (!detected.startsWith("text/")) {
                    throw mismatch();
                }
                decodeUtf8Strict(content);
            }
            default -> throw mismatch();
        }
        return new ValidatedFile(claimed, name, sha256(content), content.length);
    }

    /** Keeps only a display name: no directories, no control characters, bounded length. */
    static String safeFilename(String original) {
        String n = original == null ? "" : original;
        n = n.substring(Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\')) + 1);
        n = n.replaceAll("[\\p{Cc}\\p{Cf}\"<>|:*?]", "").strip();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) {
            throw DocumentRejectedException.invalid("INVALID_FILENAME", "The file name is not valid");
        }
        if (n.length() > MAX_FILENAME) {
            int dot = n.lastIndexOf('.');
            String ext = dot > 0 ? n.substring(dot) : "";
            n = n.substring(0, MAX_FILENAME - ext.length()) + ext;
        }
        return n;
    }

    /** Strict UTF-8 decoding (malformed input is an error); a leading BOM is removed. NUL bytes are rejected. */
    public static String decodeUtf8Strict(byte[] content) {
        for (byte b : content) {
            if (b == 0) {
                throw DocumentRejectedException.invalid("INVALID_ENCODING", "Text files must be UTF-8 without NUL bytes");
            }
        }
        try {
            String s = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
            return s.startsWith("\uFEFF") ? s.substring(1) : s;
        } catch (CharacterCodingException e) {
            throw DocumentRejectedException.invalid("INVALID_ENCODING", "Text files must be UTF-8 encoded");
        }
    }

    private String detect(byte[] content) {
        // no file name hint: the type is decided by the content only
        try (TikaInputStream in = TikaInputStream.get(content)) {
            MediaType type = detector.detect(in, new Metadata(), new ParseContext());
            return type.getBaseType().toString().toLowerCase(Locale.ROOT);
        } catch (IOException e) {
            throw DocumentRejectedException.invalid("UNREADABLE_FILE", "The file could not be read");
        }
    }

    private static void requireDetected(String detected, String expected) {
        if (!expected.equals(detected)) {
            throw mismatch();
        }
    }

    private static DocumentRejectedException mismatch() {
        return DocumentRejectedException.unsupported("FILE_TYPE_MISMATCH",
                "The file content does not match its extension or is not an accepted format");
    }

    private void checkPdf(byte[] content) {
        try (PDDocument doc = Loader.loadPDF(content)) {
            if (doc.isEncrypted()) {
                throw DocumentRejectedException.invalid("ENCRYPTED_FILE", "Encrypted PDF files are not accepted");
            }
            if (doc.getNumberOfPages() > limits.maxPdfPages()) {
                throw DocumentRejectedException.invalid("PAGE_LIMIT_EXCEEDED",
                        "The PDF exceeds the maximum of " + limits.maxPdfPages() + " pages");
            }
            if (doc.getNumberOfPages() == 0) {
                throw DocumentRejectedException.invalid("UNREADABLE_FILE", "The PDF has no pages");
            }
        } catch (InvalidPasswordException e) {
            throw DocumentRejectedException.invalid("ENCRYPTED_FILE", "Encrypted PDF files are not accepted");
        } catch (IOException e) {
            throw DocumentRejectedException.invalid("UNREADABLE_FILE", "The PDF could not be read");
        }
    }

    /**
     * Streams through the ZIP container without extracting it: entry count, total and per-entry expansion are
     * bounded; macro projects, ActiveX / OLE payloads, path traversal and external relationships (other than
     * plain hyperlinks) are rejected.
     */
    private void checkOoxml(byte[] content) {
        long total = 0;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                entries++;
                if (entries > limits.maxArchiveEntries()) {
                    throw archiveLimit();
                }
                String name = e.getName();
                String lower = name.toLowerCase(Locale.ROOT);
                if (name.startsWith("/") || name.contains("..") || name.contains("\\")) {
                    throw DocumentRejectedException.invalid("INVALID_ARCHIVE", "The document container is invalid");
                }
                // printerSettings*.bin is harmless printer metadata; embedded objects and macros are not
                if (lower.endsWith("vbaproject.bin") || lower.contains("vbadata") || lower.contains("/activex/")
                        || lower.contains("/embeddings/")) {
                    throw DocumentRejectedException.unsupported("MACRO_NOT_ALLOWED",
                            "Documents with macros or embedded binaries are not accepted");
                }
                long entrySize = 0;
                byte[] buf = new byte[8192];
                boolean rels = lower.endsWith(".rels");
                StringBuilder relText = rels ? new StringBuilder() : null;
                int n;
                while ((n = zip.read(buf)) > 0) {
                    entrySize += n;
                    total += n;
                    if (total > limits.maxArchiveExpandedBytes()) {
                        throw archiveLimit();
                    }
                    if (rels && relText.length() < 1_000_000) {
                        relText.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    }
                }
                long compressed = e.getCompressedSize();
                if (compressed > 0 && entrySize / compressed > limits.maxCompressionRatio() && entrySize > 1_000_000) {
                    throw archiveLimit();
                }
                if (rels) {
                    checkRelationships(relText.toString());
                }
            }
        } catch (IOException ex) {
            throw DocumentRejectedException.invalid("INVALID_ARCHIVE", "The document container is invalid");
        }
        if (entries == 0) {
            throw DocumentRejectedException.invalid("INVALID_ARCHIVE", "The document container is invalid");
        }
    }

    private static void checkRelationships(String xml) {
        Matcher m = EXTERNAL_REL.matcher(xml);
        while (m.find()) {
            Matcher type = REL_TYPE.matcher(m.group());
            String t = type.find() ? type.group(1) : "";
            if (!t.endsWith("/hyperlink")) {
                throw DocumentRejectedException.invalid("EXTERNAL_RESOURCE_NOT_ALLOWED",
                        "Documents that load external resources are not accepted");
            }
        }
    }

    private static DocumentRejectedException archiveLimit() {
        return DocumentRejectedException.invalid("ARCHIVE_LIMIT_EXCEEDED", "The document container exceeds the size limits");
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
