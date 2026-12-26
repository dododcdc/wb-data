package com.wbdata.operations.dto;

import java.util.List;

public record BackfillIntradayFilter(
        String mode,
        Integer lastCount,
        List<String> dailyTimes
) {
    public static final String MODE_ALL = "ALL";
    public static final String MODE_LAST_N = "LAST_N";
    public static final String MODE_SELECTED_TIMES = "SELECTED_TIMES";
}
