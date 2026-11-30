package com.peoplemind.ai.ai;

import java.util.Collection;

/** Data classification, ordered from least to most sensitive. */
public enum Classification {
    PUBLIC, INTERNAL, CONFIDENTIAL, RESTRICTED;

    public boolean atLeast(Classification other) {
        return ordinal() >= other.ordinal();
    }

    public static Classification max(Classification a, Classification b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.atLeast(b) ? a : b;
    }

    /** Highest classification of all inputs; an empty or unknown set is treated as INTERNAL (fail closed). */
    public static Classification effective(Collection<Classification> parts) {
        Classification result = null;
        for (Classification c : parts) {
            result = max(result, c == null ? INTERNAL : c);
        }
        return result == null ? INTERNAL : result;
    }
}
