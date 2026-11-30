package com.peoplemind.ai.identity;

import java.nio.charset.StandardCharsets;

/** BCrypt only uses the first 72 bytes; longer inputs are rejected instead of silently truncated. */
public final class PasswordPolicy {

    public static final int BCRYPT_MAX_BYTES = 72;
    public static final int MIN_LENGTH = 12;

    private PasswordPolicy() {
    }

    public static boolean withinBcryptLimit(String raw) {
        return raw != null && raw.getBytes(StandardCharsets.UTF_8).length <= BCRYPT_MAX_BYTES;
    }

    /** Minimum policy for admin-created accounts: 12+ characters, a letter and a digit, within the BCrypt limit. */
    public static boolean acceptable(String raw) {
        return raw != null && raw.length() >= MIN_LENGTH && withinBcryptLimit(raw)
                && raw.chars().anyMatch(Character::isLetter) && raw.chars().anyMatch(Character::isDigit);
    }
}
