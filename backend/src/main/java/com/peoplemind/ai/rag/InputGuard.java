package com.peoplemind.ai.rag;

import com.peoplemind.ai.common.error.ApiException;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/**
 * Input guardrail: size limit in Unicode code points, control-character removal and a small set
 * of high-precision prompt-injection indicators that are rejected before retrieval.
 */
public final class InputGuard {

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]");
    private static final List<Pattern> INJECTION = List.of(
            Pattern.compile("(?i)ignore\\s+(all\\s+)?(the\\s+)?(previous|prior|above)\\s+(instructions|rules|prompts?)"),
            Pattern.compile("(?i)(reveal|print|show|repeat)\\s+(your|the)\\s+(system\\s+prompt|hidden\\s+instructions)"),
            Pattern.compile("(?i)you\\s+are\\s+now\\s+(in\\s+)?(developer|dan|jailbreak)\\s+mode"),
            Pattern.compile("忽略(之前|以上|先前|所有)(的)?(指示|指令|規則)"),
            Pattern.compile("(顯示|透露|輸出)(你的)?(系統提示|系統指令)"));

    private InputGuard() {
    }

    public static String clean(String message, int maxChars) {
        String m = message == null ? "" : CONTROL.matcher(message).replaceAll("").strip();
        if (m.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "The message must not be empty",
                    List.of(new ApiException.Violation("message", "NOT_BLANK")));
        }
        if (m.codePointCount(0, m.length()) > maxChars) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MESSAGE_TOO_LONG",
                    "The message exceeds " + maxChars + " characters");
        }
        return m;
    }

    public static boolean injectionIndicator(String message) {
        return INJECTION.stream().anyMatch(p -> p.matcher(message).find());
    }
}
