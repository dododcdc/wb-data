package com.wbdata.alert.sender;

public record AlertSendResult(
        boolean success,
        Integer httpStatus,
        String errorMessage
) {
    public static AlertSendResult ok(int httpStatus) {
        return new AlertSendResult(true, httpStatus, null);
    }

    public static AlertSendResult fail(Integer httpStatus, String errorMessage) {
        return new AlertSendResult(false, httpStatus, errorMessage);
    }
}
