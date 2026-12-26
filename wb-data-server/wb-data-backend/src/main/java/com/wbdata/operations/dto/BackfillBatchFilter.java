package com.wbdata.operations.dto;

public record BackfillBatchFilter(
        String status,
        String branch,
        String keyword,
        Long createdBy,
        String createdFrom,
        String createdTo
) {
}
