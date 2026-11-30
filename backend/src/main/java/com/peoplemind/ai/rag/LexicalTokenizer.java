package com.peoplemind.ai.rag;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BM25 tokenizer: NFKC + lower case; English is split into words, Chinese into character unigrams and
 * bigrams. HR policy identifiers (HR-POL-001), ISO dates (2026-01-01, also 2026年1月1日) and numbers (2,000 -> 2000)
 * are kept as single tokens. Hyphenated identifiers that contain a digit are additionally split into their parts,
 * so "HR-POL-001" also matches "POL 001"; hyphenated words without digits (multi-factor) are split only.
 */
public final class LexicalTokenizer {

    private static final Pattern TOKEN = Pattern.compile(
            "(?<date>\\d{4}-\\d{1,2}-\\d{1,2})"
            + "|(?<zhdate>\\d{4}年\\d{1,2}月\\d{1,2}日)"
            + "|(?<compound>[\\p{IsLatin}\\p{Nd}]+(?:-[\\p{IsLatin}\\p{Nd}]+)+)"
            + "|(?<alnum>(?=[\\p{IsLatin}\\p{Nd}]*\\d)(?=[\\p{IsLatin}\\p{Nd}]*\\p{IsLatin})[\\p{IsLatin}\\p{Nd}]+)"
            + "|(?<number>\\d+(?:[.,]\\d+)*)"
            + "|(?<word>\\p{IsLatin}+)"
            + "|(?<han>\\p{IsHan}+)");
    private static final Pattern ZH_DATE = Pattern.compile("(\\d{4})年(\\d{1,2})月(\\d{1,2})日");
    private static final Pattern WORD_PART = Pattern.compile("\\d+(?:[.,]\\d+)*|\\p{IsLatin}+");
    private static final Pattern HAS_DIGIT = Pattern.compile("\\d");

    private LexicalTokenizer() {
    }

    public static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        String norm = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        Matcher m = TOKEN.matcher(norm);
        while (m.find()) {
            if (m.group("date") != null) {
                out.add(isoDate(m.group("date").split("-")));
            } else if (m.group("zhdate") != null) {
                Matcher z = ZH_DATE.matcher(m.group("zhdate"));
                z.matches();
                out.add(isoDate(new String[] {z.group(1), z.group(2), z.group(3)}));
            } else if (m.group("compound") != null) {
                String c = m.group("compound");
                if (HAS_DIGIT.matcher(c).find()) {
                    out.add(c);
                }
                Matcher p = WORD_PART.matcher(c);
                while (p.find()) {
                    out.add(number(p.group()));
                }
            } else if (m.group("alnum") != null) {
                out.add(m.group("alnum"));
            } else if (m.group("number") != null) {
                out.add(number(m.group("number")));
            } else if (m.group("word") != null) {
                out.add(m.group("word"));
            } else {
                int[] cps = m.group("han").codePoints().toArray();
                for (int i = 0; i < cps.length; i++) {
                    out.add(new String(cps, i, 1));
                    if (i + 1 < cps.length) {
                        out.add(new String(cps, i, 2));
                    }
                }
            }
        }
        return out;
    }

    private static String isoDate(String[] p) {
        return p[0] + "-" + pad(p[1]) + "-" + pad(p[2]);
    }

    private static String pad(String s) {
        return s.length() == 1 ? "0" + s : s;
    }

    /** Thousands separators are removed (2,000 -> 2000); a decimal point is kept (1.5). */
    private static String number(String s) {
        if (s.indexOf(',') < 0) {
            return s;
        }
        return s.replace(",", "");
    }
}
