package com.wbdata.auth.service;

import com.wbdata.auth.entity.WbAuthSession;
import com.wbdata.auth.mapper.WbAuthSessionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

@Component
@RequiredArgsConstructor
public class MySqlAuthSessionStore implements AuthSessionStore {

    private final WbAuthSessionMapper sessionMapper;

    @Override
    public void save(PersistedSession session) {
        WbAuthSession entity = new WbAuthSession();
        entity.setTokenHash(session.tokenHash());
        entity.setUserId(session.userId());
        entity.setAuthVersion(session.authVersion());
        entity.setExpiresAt(LocalDateTime.ofInstant(session.expiresAt(), ZoneOffset.UTC));
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        sessionMapper.insert(entity);
    }

    @Override
    public Optional<PersistedSession> findByTokenHash(String tokenHash) {
        WbAuthSession entity = sessionMapper.selectById(tokenHash);
        if (entity == null || entity.getUserId() == null || entity.getExpiresAt() == null) {
            return Optional.empty();
        }
        long authVersion = entity.getAuthVersion() == null ? 0L : entity.getAuthVersion();
        return Optional.of(new PersistedSession(
                entity.getTokenHash(),
                entity.getUserId(),
                authVersion,
                entity.getExpiresAt().toInstant(ZoneOffset.UTC)
        ));
    }

    @Override
    public void deleteByTokenHash(String tokenHash) {
        sessionMapper.deleteById(tokenHash);
    }

    @Override
    public void deleteByUserId(Long userId) {
        if (userId != null) {
            sessionMapper.deleteByUserId(userId);
        }
    }

    @Override
    public int deleteExpired(Instant cutoff) {
        return sessionMapper.deleteExpired(LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC));
    }
}
