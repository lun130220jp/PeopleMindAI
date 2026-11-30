package com.peoplemind.ai.knowledge;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** Unicode NFC normalisation, control character removal and a simple zh-Hant / en / bilingual heuristic. */
public final class TextNormalizer {

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]");
    private static final Pattern SPACES = Pattern.compile("[\\t \\u00A0\\u3000]+");

    private TextNormalizer() {
    }

    /** NFC, no BOM / control / format characters, single spaces, trimmed. Newlines are preserved. */
    public static String normalize(String s) {
        if (s == null) {
            return "";
        }
        String n = Normalizer.normalize(s, Normalizer.Form.NFC).replace("\r\n", "\n").replace('\r', '\n');
        n = CONTROL.matcher(n).replaceAll("");
        n = SPACES.matcher(n).replaceAll(" ");
        StringBuilder out = new StringBuilder(n.length());
        for (String line : n.split("\n", -1)) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(line.strip());
        }
        return out.toString().strip();
    }

    /** Joins two wrapped lines: CJK text is joined without a space, Latin text with one. */
    public static String joinWrapped(String a, String b) {
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        if (a.endsWith("-") && a.length() > 1 && Character.isLetter(a.charAt(a.length() - 2))
                && Character.isLowerCase(b.charAt(0))) {
            // hyphenated line break inside an e-mail address or word, e.g. "it-" + "help@..."
            return a + b;
        }
        return isCjk(a.codePointBefore(a.length())) || isCjk(b.codePointAt(0)) ? a + b : a + " " + b;
    }

    /**
     * Language of a text: {@code zh-Hant} when Han characters dominate, {@code en} when Latin letters dominate,
     * otherwise {@code bilingual}. One Han character is weighted like a four-letter Latin word fragment.
     */
    public static String language(String text) {
        long han = 0;
        long latin = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                han++;
            } else if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN) {
                latin++;
            }
            i += Character.charCount(cp);
        }
        double hanWeight = han * 4.0;
        double total = hanWeight + latin;
        if (total == 0) {
            return "en";
        }
        double share = hanWeight / total;
        if (share >= 0.8) {
            return "zh-Hant";
        }
        if (share <= 0.2) {
            return "en";
        }
        return "bilingual";
    }

    static boolean isCjk(int cp) {
        Character.UnicodeScript s = Character.UnicodeScript.of(cp);
        return s == Character.UnicodeScript.HAN || s == Character.UnicodeScript.HIRAGANA
                || s == Character.UnicodeScript.KATAKANA || (cp >= 0x3000 && cp <= 0x303F) || (cp >= 0xFF00 && cp <= 0xFFEF);
    }
}
