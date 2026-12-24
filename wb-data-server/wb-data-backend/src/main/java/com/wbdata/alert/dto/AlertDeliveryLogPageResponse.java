package com.wbdata.alert.dto;

import java.util.List;

public record AlertDeliveryLogPageResponse(
        List<AlertDeliveryLogItemResponse> records,
        long total,
        int page,
        int pageSize
) {
}
