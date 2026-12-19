package com.wbdata.offline.transfer.service;

import com.wbdata.datasource.entity.DataSource;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcDriverCatalogTest {

    @Test
    void appendsAllowedPostgreSqlJdbcParams() {
        JdbcDriverCatalog catalog = new JdbcDriverCatalog("");
        DataSource ds = new DataSource();
        ds.setType("POSTGRESQL");
        ds.setHost("ep-example.neon.tech");
        ds.setPort(5432);
        ds.setDatabaseName("db01");
        ds.setConnectionParams(Map.of("jdbcParams", "sslmode=require&channelBinding=require"));

        JdbcDriverCatalog.JdbcConnection resolved = catalog.resolve(ds, "db01");
        assertThat(resolved.url())
                .isEqualTo("jdbc:postgresql://ep-example.neon.tech:5432/db01?sslmode=require&channelBinding=require");
        assertThat(resolved.driver()).isEqualTo("org.postgresql.Driver");
    }

    @Test
    void rejectsDisallowedPostgreSqlJdbcParams() {
        JdbcDriverCatalog catalog = new JdbcDriverCatalog("");
        DataSource ds = new DataSource();
        ds.setType("POSTGRESQL");
        ds.setHost("ep-example.neon.tech");
        ds.setPort(5432);
        ds.setDatabaseName("db01");
        ds.setConnectionParams(Map.of("jdbcParams", "socketFactory=evil.Class"));

        assertThatThrownBy(() -> catalog.resolve(ds, "db01"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不允许的 JDBC 连接参数");
    }
}
