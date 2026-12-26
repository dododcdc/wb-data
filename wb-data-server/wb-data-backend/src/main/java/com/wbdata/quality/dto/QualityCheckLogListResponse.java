package com.wbdata.quality.dto;

import java.util.List;

public record QualityCheckLogListResponse(
        List<QualityCheckRunResponse> records,
        long total,
        int page,
        int pageSize
) {
}
