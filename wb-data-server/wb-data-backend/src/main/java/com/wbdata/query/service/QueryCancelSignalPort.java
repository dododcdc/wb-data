package com.wbdata.query.service;

import java.time.Duration;
import java.util.Collection;
import java.util.List;

/**
 * 跨副本交互式慢 SQL 取消信令端口：支持在副本 B 点击「停止」中断正在副本 A 执行的 JDBC 查询。
 */
public interface QueryCancelSignalPort {

    record CancelSignal(
            String queryId,
            Long requesterUserId,
            boolean requesterIsAdmin
    ) {
    }

    void publish(String queryId, Long requesterUserId, boolean requesterIsAdmin, Duration ttl);

    List<CancelSignal> findActiveSignals(Collection<String> queryIds);

    void consumeAll(String queryId);

    void consumeOne(String queryId, Long requesterUserId);
}
