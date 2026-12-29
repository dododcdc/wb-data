package com.wbdata.common.observability;

/**
 * 安全审计事件下游接收器（例如异步落库服务）。实现必须非阻塞且不得影响主业务链路。
 */
@FunctionalInterface
public interface SecurityAuditSink {
    void accept(SecurityAuditRecord record);
}
