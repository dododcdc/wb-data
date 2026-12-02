package com.wbdata.datasource.plugin;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.wbdata.datasource.entity.DataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HikariCP 连接池管理器
 * 使用 Caffeine 作为 LRU/时间过期缓存，使不活跃的数据源连接池自动关闭和淘汰
 *
 * <p>架构:
 * <pre>
 *   Caffeine Cache&lt;(dsId, jdbcUrl), HikariDataSource&gt;
 *     (dsId=1, jdbc:.../db1) → HikariCP 池 [conn1, conn2, ...]
 *     (dsId=1, jdbc:.../db2) → HikariCP 池 [conn1, ...]
 *     (30 分钟空闲 → 自动关闭和淘汰)
 * </pre>
 */
@Component
public class DataSourceConnectionPoolManager {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConnectionPoolManager.class);
    private static final Set<String> REGISTERED_DRIVERS = ConcurrentHashMap.newKeySet();

    /** 最多同时保持活跃连接池的数据源数量 */
    private static final int MAX_POOL_COUNT = 50;

    /** 空闲多少分钟后淘汰连接池 */
    private static final long EXPIRE_AFTER_ACCESS_MINUTES = 30;

    private final PoolFactory poolFactory;
    private final Cache<PoolKey, ManagedPool> poolCache;
    private final Set<ManagedPool> pendingClosePools = ConcurrentHashMap.newKeySet();

    record PoolKey(Long dataSourceId, String jdbcUrl) {
    }

    @FunctionalInterface
    interface PoolFactory {
        HikariDataSource create(DataSource ds, String jdbcUrl, String driverClassName, ClassLoader driverClassLoader);
    }

    @Autowired
    public DataSourceConnectionPoolManager() {
        this(null);
    }

    DataSourceConnectionPoolManager(PoolFactory poolFactory) {
        this(poolFactory, MAX_POOL_COUNT);
    }

    DataSourceConnectionPoolManager(PoolFactory poolFactory, long maxPoolCount) {
        this.poolFactory = poolFactory != null ? poolFactory : this::createPool;
        this.poolCache = Caffeine.newBuilder()
                .maximumSize(maxPoolCount)
                .expireAfterAccess(EXPIRE_AFTER_ACCESS_MINUTES, TimeUnit.MINUTES)
                .removalListener((PoolKey key, ManagedPool managed, RemovalCause cause) -> {
                    if (managed == null || cause == RemovalCause.EXPLICIT) {
                        return;
                    }
                    log.info("淘汰数据源连接池, poolKey={}, 原因={}", key, cause);
                    managed.retire(pendingClosePools);
                })
                .build();
    }

    /**
     * 获取给定数据源的池化 JDBC 连接
     * 首次访问时创建 HikariCP 连接池
     *
     * @param ds 数据源实体
     * @param jdbcUrl JDBC URL（由插件提供）
     * @param driverClassName JDBC 驱动类名（由插件提供）
     * @return 来自连接池的活跃 JDBC 连接
     */
    public Connection getConnection(DataSource ds, String jdbcUrl, String driverClassName, ClassLoader driverClassLoader)
            throws SQLException {
        PoolKey poolKey = new PoolKey(ds.getId(), jdbcUrl);
        for (int attempt = 0; attempt < 3; attempt++) {
            ManagedPool managed = poolCache.get(poolKey,
                    key -> new ManagedPool(poolFactory.create(ds, jdbcUrl, driverClassName, driverClassLoader)));
            if (managed.tryAcquireLease()) {
                return leaseConnection(managed);
            }
            poolCache.asMap().remove(poolKey, managed);
        }
        ManagedPool fresh = new ManagedPool(poolFactory.create(ds, jdbcUrl, driverClassName, driverClassLoader));
        if (!fresh.tryAcquireLease()) {
            throw new SQLException("连接池已关闭: " + poolKey);
        }
        poolCache.put(poolKey, fresh);
        return leaseConnection(fresh);
    }

    private Connection leaseConnection(ManagedPool managed) throws SQLException {
        try {
            return wrapConnection(managed.delegate.getConnection(), managed);
        } catch (Throwable error) {
            managed.releaseLease(pendingClosePools);
            throw error;
        }
    }

    private Connection wrapConnection(Connection raw, ManagedPool managed) {
        AtomicBoolean closed = new AtomicBoolean(false);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName()) && method.getParameterCount() == 0) {
                        if (closed.compareAndSet(false, true)) {
                            try {
                                return method.invoke(raw, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            } finally {
                                managed.releaseLease(pendingClosePools);
                            }
                        }
                        return null;
                    }
                    if ("unwrap".equals(method.getName()) && method.getParameterCount() == 1
                            && Connection.class.equals(args[0])) {
                        return raw;
                    }
                    if ("equals".equals(method.getName()) && method.getParameterCount() == 1) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(method.getName()) && method.getParameterCount() == 0) {
                        return System.identityHashCode(proxy);
                    }
                    try {
                        return method.invoke(raw, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /**
     * 使给定数据源的所有连接池（包括不同目标库对应的池）失效并关闭
     * 应在数据源更新或删除时调用
     */
    public void invalidate(Long dataSourceId) {
        if (dataSourceId == null) {
            return;
        }
        List<PoolKey> matchingKeys = poolCache.asMap().keySet().stream()
                .filter(key -> Objects.equals(key.dataSourceId(), dataSourceId))
                .toList();
        for (PoolKey key : matchingKeys) {
            ManagedPool managed = poolCache.asMap().remove(key);
            if (managed != null && !managed.isClosed()) {
                log.info("使数据源连接池失效, dataSourceId={}", dataSourceId);
                managed.forceClose(pendingClosePools);
            }
        }
    }

    private static final class ManagedPool {
        private final HikariDataSource delegate;
        private final AtomicInteger activeLeases = new AtomicInteger(0);
        private final AtomicBoolean retired = new AtomicBoolean(false);

        private ManagedPool(HikariDataSource delegate) {
            this.delegate = delegate;
        }

        private boolean tryAcquireLease() {
            while (true) {
                if (retired.get() || delegate.isClosed()) {
                    return false;
                }
                activeLeases.incrementAndGet();
                if (!retired.get() && !delegate.isClosed()) {
                    return true;
                }
                if (activeLeases.decrementAndGet() == 0 && retired.get()) {
                    closeDelegate();
                }
            }
        }

        private void releaseLease(Set<ManagedPool> pendingClosePools) {
            int remaining = activeLeases.decrementAndGet();
            if (remaining <= 0 && retired.get()) {
                pendingClosePools.remove(this);
                closeDelegate();
            }
        }

        private void retire(Set<ManagedPool> pendingClosePools) {
            retired.set(true);
            if (activeLeases.get() <= 0) {
                pendingClosePools.remove(this);
                closeDelegate();
            } else {
                pendingClosePools.add(this);
            }
        }

        private void forceClose(Set<ManagedPool> pendingClosePools) {
            retired.set(true);
            pendingClosePools.remove(this);
            closeDelegate();
        }

        private boolean isClosed() {
            return delegate.isClosed();
        }

        private void closeDelegate() {
            if (!delegate.isClosed()) {
                delegate.close();
            }
        }
    }

    private HikariDataSource createPool(
            DataSource ds,
            String jdbcUrl,
            String driverClassName,
            ClassLoader driverClassLoader) {
        log.info("创建新的连接池, dataSourceId={}, type={}, url={}",
                ds.getId(), ds.getType(), jdbcUrl);
        registerDriverIfNeeded(driverClassName, driverClassLoader);
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        if (ds.getUsername() != null && !ds.getUsername().isBlank()) {
            config.setUsername(ds.getUsername());
        }
        if (ds.getPassword() != null && !ds.getPassword().isBlank()) {
            config.setPassword(ds.getPassword());
        }
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);     // 10 秒
        config.setIdleTimeout(600_000);          // 10 分钟
        config.setMaxLifetime(1_800_000);        // 30 分钟
        config.setPoolName("wb-pool-ds-" + ds.getId() + "-" + Integer.toHexString(jdbcUrl.hashCode()));
        config.setAutoCommit(true);
        return new HikariDataSource(config);
    }

    private void registerDriverIfNeeded(String driverClassName, ClassLoader driverClassLoader) {
        if (driverClassName == null || driverClassName.isBlank()) {
            return;
        }
        ClassLoader effectiveClassLoader = driverClassLoader != null
                ? driverClassLoader
                : Thread.currentThread().getContextClassLoader();
        String registrationKey = driverClassName + '@' + System.identityHashCode(effectiveClassLoader);
        if (REGISTERED_DRIVERS.contains(registrationKey)) {
            return;
        }
        synchronized (REGISTERED_DRIVERS) {
            if (REGISTERED_DRIVERS.contains(registrationKey)) {
                return;
            }
            try {
                Driver driver = (Driver) Class.forName(driverClassName, true, effectiveClassLoader)
                        .getDeclaredConstructor()
                        .newInstance();
                DriverManager.registerDriver(new DriverShim(driver));
                REGISTERED_DRIVERS.add(registrationKey);
            } catch (Exception exception) {
                throw new IllegalStateException("注册 JDBC 驱动失败: " + driverClassName, exception);
            }
        }
    }

    private static final class DriverShim implements Driver {

        private final Driver driver;

        private DriverShim(Driver driver) {
            this.driver = driver;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            return driver.connect(url, info);
        }

        @Override
        public boolean acceptsURL(String url) throws SQLException {
            return driver.acceptsURL(url);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
            return driver.getPropertyInfo(url, info);
        }

        @Override
        public int getMajorVersion() {
            return driver.getMajorVersion();
        }

        @Override
        public int getMinorVersion() {
            return driver.getMinorVersion();
        }

        @Override
        public boolean jdbcCompliant() {
            return driver.jdbcCompliant();
        }

        @Override
        public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return driver.getParentLogger();
        }
    }

    @PreDestroy
    public void closeAll() {
        log.info("正在关闭所有连接池...");
        poolCache.asMap().values().forEach(managed -> managed.forceClose(pendingClosePools));
        poolCache.invalidateAll();
        pendingClosePools.forEach(ManagedPool::closeDelegate);
        pendingClosePools.clear();
    }
}
