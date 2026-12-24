package com.wbdata.alert.dto;

public record AlertChannelTestResponse(
        boolean success,
        Integer httpStatus,
        String message,
        Long deliveryLogId
) {
}
