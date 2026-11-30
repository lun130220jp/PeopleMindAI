package com.peoplemind.ai.common.web;

import java.util.List;

/** Contract page envelope: {items, page, size, totalElements}. */
public record PageResponse<T>(List<T> items, int page, int size, long totalElements) {

    public static int clampSize(Integer size) {
        if (size == null) {
            return 20;
        }
        return Math.max(1, Math.min(100, size));
    }

    public static int clampPage(Integer page) {
        return page == null ? 0 : Math.max(0, Math.min(page, 100_000));
    }
}
