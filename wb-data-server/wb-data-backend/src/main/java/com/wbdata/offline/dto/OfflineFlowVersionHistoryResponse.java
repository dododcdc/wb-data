package com.wbdata.offline.dto;

import org.springframework.lang.Nullable;

import java.util.List;

public record OfflineFlowVersionHistoryResponse(
        String branch,
        List<OfflineFlowVersionItem> items,
        long total,
        int page,
        int size,
        @Nullable OfflineFlowVersionItem currentOnline
) {
    public OfflineFlowVersionHistoryResponse(
            String branch,
            List<OfflineFlowVersionItem> items,
            long total,
            int page,
            int size) {
        this(branch, items, total, page, size, null);
    }
}
