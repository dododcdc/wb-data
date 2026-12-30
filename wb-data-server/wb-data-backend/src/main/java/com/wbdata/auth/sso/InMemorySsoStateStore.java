package com.wbdata.auth.sso;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.wbdata.auth.config.SsoSecurityProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

@Component
public class InMemorySsoStateStore implements SsoStateStore {

    private static final int MAX_ENTRIES = 10_000;

    private final Cache<String, SsoAuthTransaction> cache;
    private final Clock clock;

    @Autowired
    public InMemorySsoStateStore(SsoSecurityProperties properties) {
        this(properties, Clock.systemUTC());
    }

    InMemorySsoStateStore(SsoSecurityProperties properties, Clock clock) {
        int ttlSeconds = Math.max(30, properties.getStateTtlSeconds());
        this.clock = clock;
        this.cache = Caffeine.newBuilder()
                .maximumSize(MAX_ENTRIES)
                .expireAfterWrite(Duration.ofSeconds(ttlSeconds))
                .build();
    }

    @Override
    public void save(SsoAuthTransaction transaction) {
        if (transaction == null || transaction.state() == null || transaction.state().isBlank()) {
            throw new IllegalArgumentException("SSO transaction state must not be blank");
        }
        cache.put(transaction.state(), transaction);
    }

    @Override
    public Optional<SsoAuthTransaction> consume(String state) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        SsoAuthTransaction removed = cache.asMap().remove(state);
        if (removed == null) {
            return Optional.empty();
        }
        if (removed.expiresAt() != null && !removed.expiresAt().isAfter(Instant.now(clock))) {
            return Optional.empty();
        }
        return Optional.of(removed);
    }
}
