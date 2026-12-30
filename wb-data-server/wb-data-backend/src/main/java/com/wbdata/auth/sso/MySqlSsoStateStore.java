package com.wbdata.auth.sso;

import com.wbdata.auth.entity.WbSsoAuthState;
import com.wbdata.auth.mapper.WbSsoAuthStateMapper;
import com.wbdata.common.concurrency.DistributedLockExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * 基于 MySQL 的跨副本共享 OIDC 一次性授权事务存储（支持副本 A 发起、副本 B 完成回调且严格单次消费）。
 */
@Slf4j
@Primary
@Component
public class MySqlSsoStateStore implements SsoStateStore {

    private final WbSsoAuthStateMapper stateMapper;
    private final Clock clock;
    @Autowired(required = false)
    private DistributedLockExecutor distributedLockExecutor;

    @Autowired
    public MySqlSsoStateStore(WbSsoAuthStateMapper stateMapper) {
        this(stateMapper, Clock.systemUTC());
    }

    MySqlSsoStateStore(WbSsoAuthStateMapper stateMapper, Clock clock) {
        this.stateMapper = stateMapper;
        this.clock = clock;
    }

    @Override
    public void save(SsoAuthTransaction transaction) {
        if (transaction == null || transaction.state() == null || transaction.state().isBlank()) {
            throw new IllegalArgumentException("SSO transaction state must not be blank");
        }
        WbSsoAuthState entity = new WbSsoAuthState();
        entity.setState(transaction.state());
        entity.setProviderId(transaction.providerId());
        entity.setNonce(transaction.nonce());
        entity.setCodeVerifier(transaction.codeVerifier());
        entity.setBrowserBindingToken(transaction.browserBindingToken());
        entity.setReturnTo(transaction.returnTo() != null ? transaction.returnTo() : "/");
        entity.setExpiresAt(LocalDateTime.ofInstant(transaction.expiresAt(), ZoneOffset.UTC));
        entity.setCreatedAt(LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC));
        stateMapper.insert(entity);
    }

    @Override
    @Transactional
    public Optional<SsoAuthTransaction> consume(String state) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        WbSsoAuthState entity = stateMapper.selectForUpdate(state);
        if (entity == null) {
            return Optional.empty();
        }
        stateMapper.deleteById(entity.getState());
        Instant expiresAt = entity.getExpiresAt() != null ? entity.getExpiresAt().toInstant(ZoneOffset.UTC) : null;
        if (expiresAt != null && !expiresAt.isAfter(Instant.now(clock))) {
            return Optional.empty();
        }
        return Optional.of(new SsoAuthTransaction(
                entity.getState(),
                entity.getProviderId(),
                entity.getNonce(),
                entity.getCodeVerifier(),
                entity.getBrowserBindingToken(),
                entity.getReturnTo(),
                expiresAt
        ));
    }

    @Scheduled(cron = "${wbdata.security.sso.state-cleanup-cron:0 20 * * * *}")
    public void cleanupExpiredStatesScheduled() {
        if (distributedLockExecutor != null) {
            distributedLockExecutor.runIfAcquired(
                    "sched:sso-state-cleanup",
                    Duration.ofMinutes(5),
                    Duration.ofSeconds(30),
                    this::cleanupExpiredStates);
            return;
        }
        cleanupExpiredStates();
    }

    public int cleanupExpiredStates() {
        try {
            int deleted = stateMapper.deleteExpired(LocalDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC));
            if (deleted > 0) {
                log.debug("已清理过期 OIDC state 记录: count={}", deleted);
            }
            return deleted;
        } catch (RuntimeException ex) {
            log.warn("清理过期 OIDC state 记录失败: {}", ex.getMessage());
            return 0;
        }
    }
}
