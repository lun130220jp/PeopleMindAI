package com.peoplemind.ai.identity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

    @Test
    void bcryptLimitIsMeasuredInUtf8Bytes() {
        assertThat(PasswordPolicy.withinBcryptLimit("a".repeat(72))).isTrue();
        assertThat(PasswordPolicy.withinBcryptLimit("a".repeat(73))).isFalse();
        // 25 three-byte characters = 75 bytes although only 25 characters
        assertThat(PasswordPolicy.withinBcryptLimit("密".repeat(25))).isFalse();
    }

    @Test
    void adminCreatedPasswordsNeedLengthLettersAndDigits() {
        assertThat(PasswordPolicy.acceptable("short1")).isFalse();
        assertThat(PasswordPolicy.acceptable("onlyletterslong")).isFalse();
        assertThat(PasswordPolicy.acceptable("123456789012")).isFalse();
        assertThat(PasswordPolicy.acceptable("Valid-pass-2026")).isTrue();
    }
}
