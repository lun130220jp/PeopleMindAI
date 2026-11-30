package com.peoplemind.ai.knowledge;

import com.peoplemind.ai.common.config.RagProperties;
import com.peoplemind.ai.knowledge.ParsedDocument.Block;
import com.peoplemind.ai.knowledge.ParsedDocument.Kind;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Structure-first chunking: sections are split at headings and PDF page boundaries first, then packed
 * by sentence to the token budget (400 tokens, 80 tokens overlap, 50 tokens minimum). Every chunk keeps its page
 * number (PDF only), section path, language and a reproducible id {@code UUIDv5(versionId:index)} so a retried
 * ingestion overwrites the same Qdrant points instead of duplicating them.
 */
@Component
public class Chunker {

    /** Namespace for chunk ids (fixed; changing it would orphan existing Qdrant points). */
    static final UUID CHUNK_NAMESPACE = UUID.fromString("5b0e6a4c-2f8e-4d0b-9c61-7a3f1e2d4c58");
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?;])\\s+|(?<=[。！？；])|\\n+");

    private final TokenCounter tokens;
    private final int target;
    private final int overlap;
    private final int minimum;

    public Chunker(TokenCounter tokens, RagProperties rag) {
        this.tokens = tokens;
        this.target = rag.chunkTokens();
        this.overlap = rag.chunkOverlapTokens();
        this.minimum = rag.chunkMinTokens();
    }

    public record Chunk(UUID id, int index, String text, Integer pageNumber, String sectionPath, String language,
            int tokenCount, String contentHash, int charStart, int charEnd) {
    }

    /** A heading section on one page. */
    private record Segment(String sectionPath, Integer page, String text) {
    }

    public List<Chunk> chunk(UUID versionId, ParsedDocument doc) {
        List<Segment> segments = merge(segments(doc));
        List<String> texts = new ArrayList<>();
        List<Segment> owners = new ArrayList<>();
        for (Segment s : segments) {
            for (String piece : split(s.text())) {
                texts.add(piece);
                owners.add(s);
            }
        }
        List<Chunk> out = new ArrayList<>(texts.size());
        int offset = 0;
        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i);
            Segment s = owners.get(i);
            int start = offset;
            offset += t.length();
            out.add(new Chunk(chunkId(versionId, i), i, t, s.page(), s.sectionPath(), TextNormalizer.language(t),
                    Math.max(1, tokens.count(t)), sha256(t), start, Math.max(start + 1, offset)));
        }
        return out;
    }

    private List<Segment> segments(ParsedDocument doc) {
        List<Segment> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        String path = null;
        Integer page = null;
        for (Block b : doc.blocks()) {
            boolean boundary = b.kind() == Kind.HEADING || !Objects.equals(page, b.pageNumber());
            if (boundary && !sb.isEmpty()) {
                out.add(new Segment(path, page, sb.toString().strip()));
                sb.setLength(0);
            }
            if (sb.isEmpty()) {
                path = b.sectionPath();
                page = b.pageNumber();
            }
            sb.append(b.kind() == Kind.LIST_ITEM ? "- " : "").append(b.text()).append('\n');
        }
        if (!sb.isEmpty()) {
            out.add(new Segment(path, page, sb.toString().strip()));
        }
        return out;
    }

    /**
     * Segments below the minimum size are merged with the following segment of the same page (or the previous one
     * at the end of a page) while the result stays within the target. The section path lists the merged sections.
     */
    private List<Segment> merge(List<Segment> in) {
        List<Segment> out = new ArrayList<>();
        Segment pending = null;
        for (Segment s : in) {
            if (pending == null) {
                pending = s;
                continue;
            }
            boolean samePage = Objects.equals(pending.page(), s.page());
            int combined = tokens.count(pending.text()) + tokens.count(s.text());
            // a heading-only segment always joins the following section, whatever its size (no title-only chunks)
            boolean headingOnly = pending.sectionPath() != null && pending.text().equals(leaf(pending.sectionPath()));
            if (samePage && tokens.count(pending.text()) < minimum && (combined <= target || headingOnly)) {
                pending = new Segment(joinPaths(pending.sectionPath(), s.sectionPath()), pending.page(),
                        pending.text() + "\n" + s.text());
            } else {
                out.add(pending);
                pending = s;
            }
        }
        if (pending != null) {
            Segment last = out.isEmpty() ? null : out.getLast();
            if (last != null && tokens.count(pending.text()) < minimum && Objects.equals(last.page(), pending.page())
                    && tokens.count(last.text()) + tokens.count(pending.text()) <= target) {
                out.set(out.size() - 1, new Segment(joinPaths(last.sectionPath(), pending.sectionPath()), last.page(),
                        last.text() + "\n" + pending.text()));
            } else {
                out.add(pending);
            }
        }
        return out;
    }

    static String joinPaths(String a, String b) {
        if (a == null || a.isEmpty() || a.equals(b)) {
            return b;
        }
        if (b == null || b.isEmpty() || a.endsWith(" | " + leaf(b))) {
            return a;
        }
        if (b.startsWith(a + " > ")) {
            return b;   // the title-only segment merged into its first section
        }
        // "Title > A" + "Title > B" -> "Title > A | B"
        String leaf = leaf(b);
        String joined = a + " | " + leaf;
        return joined.length() > 500 ? a : joined;
    }

    private static String leaf(String path) {
        int i = path.lastIndexOf(" > ");
        return i < 0 ? path : path.substring(i + 3);
    }

    /** Sentence packing with sentence-level overlap; overlong sentences are split by characters. */
    List<String> split(String text) {
        if (tokens.count(text) <= target) {
            return List.of(text);
        }
        List<String> sentences = new ArrayList<>();
        for (String s : SENTENCE_END.split(text)) {
            String t = s.strip();
            if (t.isEmpty()) {
                continue;
            }
            if (tokens.count(t) > target) {
                sentences.addAll(hardSplit(t));
            } else {
                sentences.add(t);
            }
        }
        List<String> chunks = new ArrayList<>();
        int i = 0;
        while (i < sentences.size()) {
            List<String> current = new ArrayList<>();
            int used = 0;
            int j = i;
            while (j < sentences.size()) {
                int c = tokens.count(sentences.get(j));
                if (!current.isEmpty() && used + c > target) {
                    break;
                }
                current.add(sentences.get(j));
                used += c;
                j++;
            }
            chunks.add(join(current));
            if (j >= sentences.size()) {
                break;
            }
            // overlap: trailing sentences of this chunk, at most `overlap` tokens, but always progress
            int back = 0;
            int k = j;
            while (k - 1 > i && back + tokens.count(sentences.get(k - 1)) <= overlap) {
                back += tokens.count(sentences.get(k - 1));
                k--;
            }
            i = k;
        }
        // a tiny tail is folded into the previous chunk when it still fits
        if (chunks.size() > 1 && tokens.count(chunks.getLast()) < minimum) {
            String merged = chunks.get(chunks.size() - 2) + " " + chunks.getLast();
            if (tokens.count(merged) <= target + minimum) {
                chunks.set(chunks.size() - 2, merged);
                chunks.removeLast();
            }
        }
        return chunks;
    }

    private List<String> hardSplit(String sentence) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int[] cps = sentence.codePoints().toArray();
        while (start < cps.length) {
            int lo = start + 1;
            int hi = cps.length;
            // largest end such that the piece fits the target
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (tokens.count(new String(cps, start, mid - start)) <= target) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            out.add(new String(cps, start, lo - start).strip());
            start = lo;
        }
        return out;
    }

    private static String join(List<String> sentences) {
        StringBuilder sb = new StringBuilder();
        for (String s : sentences) {
            if (!sb.isEmpty()) {
                int last = sb.codePointBefore(sb.length());
                sb.append(TextNormalizer.isCjk(last) || TextNormalizer.isCjk(s.codePointAt(0)) ? "" : " ");
            }
            sb.append(s);
        }
        return sb.toString();
    }

    /** RFC 4122 name-based UUID version 5 (SHA-1) of {@code versionId:index}. */
    public static UUID chunkId(UUID versionId, int index) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(toBytes(CHUNK_NAMESPACE));
            sha1.update((versionId + ":" + index).getBytes(StandardCharsets.UTF_8));
            byte[] h = sha1.digest();
            h[6] = (byte) ((h[6] & 0x0f) | 0x50);
            h[8] = (byte) ((h[8] & 0x3f) | 0x80);
            long msb = 0;
            long lsb = 0;
            for (int i = 0; i < 8; i++) {
                msb = (msb << 8) | (h[i] & 0xff);
            }
            for (int i = 8; i < 16; i++) {
                lsb = (lsb << 8) | (h[i] & 0xff);
            }
            return new UUID(msb, lsb);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] toBytes(UUID u) {
        byte[] b = new byte[16];
        long msb = u.getMostSignificantBits();
        long lsb = u.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) {
            b[i] = (byte) (msb >>> (56 - 8 * i));
            b[8 + i] = (byte) (lsb >>> (56 - 8 * i));
        }
        return b;
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
