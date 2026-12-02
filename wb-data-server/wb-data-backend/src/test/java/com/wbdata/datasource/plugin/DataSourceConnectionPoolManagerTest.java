package com.wbdata.datasource.plugin;

import com.wbdata.datasource.entity.DataSource;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataSourceConnectionPoolManagerTest {

    @Test
    void isolatesPoolsPerJdbcUrlForSameDataSourceAndInvalidatesAllByDataSourceId() throws Exception {
        Map<String, HikariDataSource> createdPools = new ConcurrentHashMap<>();
        DataSourceConnectionPoolManager manager = new DataSourceConnectionPoolManager(
                (ds, jdbcUrl, driver, loader) -> {
                    HikariDataSource pool = mockPool(jdbcUrl);
                    createdPools.put(ds.getId() + "|" + jdbcUrl, pool);
                    return pool;
                });

        DataSource ds1 = dataSource(1L);
        DataSource ds2 = dataSource(2L);

        manager.getConnection(ds1, "jdbc:postgresql://pg:5432/db_a", "org.postgresql.Driver", null);
        manager.getConnection(ds1, "jdbc:postgresql://pg:5432/db_b", "org.postgresql.Driver", null);
        manager.getConnection(ds1, "jdbc:postgresql://pg:5432/db_a", "org.postgresql.Driver", null);
        manager.getConnection(ds2, "jdbc:postgresql://pg:5432/db_a", "org.postgresql.Driver", null);

        assertThat(createdPools).hasSize(3);
        verify(createdPools.get("1|jdbc:postgresql://pg:5432/db_a"), times(2)).getConnection();
        verify(createdPools.get("1|jdbc:postgresql://pg:5432/db_b"), times(1)).getConnection();

        manager.invalidate(1L);

        assertThat(createdPools.get("1|jdbc:postgresql://pg:5432/db_a").isClosed()).isTrue();
        assertThat(createdPools.get("1|jdbc:postgresql://pg:5432/db_b").isClosed()).isTrue();
        assertThat(createdPools.get("2|jdbc:postgresql://pg:5432/db_a").isClosed()).isFalse();

        manager.closeAll();
        assertThat(createdPools.get("2|jdbc:postgresql://pg:5432/db_a").isClosed()).isTrue();
    }

    @Test
    void defersClosingEvictedPoolUntilActiveConnectionCloses() throws Exception {
        Map<String, HikariDataSource> createdPools = new ConcurrentHashMap<>();
        DataSourceConnectionPoolManager manager = new DataSourceConnectionPoolManager(
                (ds, jdbcUrl, driver, loader) -> {
                    HikariDataSource pool = mockPool(jdbcUrl);
                    createdPools.put(ds.getId() + "|" + jdbcUrl, pool);
                    return pool;
                },
                1);

        DataSource ds1 = dataSource(1L);
        DataSource ds2 = dataSource(2L);

        Connection leased = manager.getConnection(ds1, "jdbc:postgresql://pg:5432/db_1", "org.postgresql.Driver", null);
        // 触发 maxSize=1 容量淘汰 ds1 的池，此时仍有活跃连接未关闭
        Connection second = manager.getConnection(ds2, "jdbc:postgresql://pg:5432/db_2", "org.postgresql.Driver", null);

        // 等待 Caffeine 异步淘汰触发
        long deadline = System.currentTimeMillis() + 2000;
        HikariDataSource evictedPool = createdPools.get("1|jdbc:postgresql://pg:5432/db_1");
        // 即使淘汰已经发生，仍在使用的池也不能提前关闭
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(evictedPool.isClosed()).isFalse();

        leased.close();
        assertThat(evictedPool.isClosed()).isTrue();

        second.close();
        manager.closeAll();
    }

    private static HikariDataSource mockPool(String jdbcUrl) {
        HikariDataSource pool = mock(HikariDataSource.class, jdbcUrl);
        AtomicBoolean closed = new AtomicBoolean(false);
        try {
            when(pool.getConnection()).thenReturn(mock(Connection.class));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        when(pool.isClosed()).thenAnswer(inv -> closed.get());
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(pool).close();
        return pool;
    }

    private static DataSource dataSource(Long id) {
        DataSource ds = new DataSource();
        ds.setId(id);
        ds.setType("POSTGRESQL");
        return ds;
    }
}
