package com.wbdata.plugin.clickhouse;

import com.wbdata.plugin.api.AbstractJdbcDataSourcePlugin;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClickHouseDataSourcePluginTest {

    @AfterEach
    void resetSupplier() {
        AbstractJdbcDataSourcePlugin.setConnectionSupplier(null);
    }

    @Test
    void buildJdbcUrlUsesHttpInterfaceAndDefaultDatabase() {
        ClickHouseDataSourcePlugin plugin = new ClickHouseDataSourcePlugin();

        String jdbcUrl = plugin.buildJdbcUrl(new DataSourceConnectionInfo(
                1L,
                "CLICKHOUSE",
                "localhost",
                8123,
                "default",
                "wbdata",
                "wbdata123",
                Map.of()
        ));

        assertThat(jdbcUrl).isEqualTo("jdbc:clickhouse://localhost:8123/default");
    }

    @Test
    void buildJdbcUrlUsesAllowedCustomJdbcParamsWhenProvided() {
        ClickHouseDataSourcePlugin plugin = new ClickHouseDataSourcePlugin();

        String jdbcUrl = plugin.buildJdbcUrl(new DataSourceConnectionInfo(
                1L,
                "CLICKHOUSE",
                "localhost",
                8123,
                "analytics",
                "wbdata",
                "wbdata123",
                Map.of("jdbcParams", "ssl=false")
        ));

        assertThat(jdbcUrl).isEqualTo("jdbc:clickhouse://localhost:8123/analytics?ssl=false");
    }

    @Test
    void rejectsDisallowedJdbcParamsAndInjectedDatabase() {
        ClickHouseDataSourcePlugin plugin = new ClickHouseDataSourcePlugin();

        assertThatThrownBy(() -> plugin.validateConnectionInfo(new DataSourceConnectionInfo(
                1L, "CLICKHOUSE", "localhost", 8123, "analytics", "wbdata", "wbdata123",
                Map.of("jdbcParams", "custom_http_params=evil"))))
                .isInstanceOf(DataSourceException.class);

        assertThatThrownBy(() -> plugin.validateConnectionInfo(new DataSourceConnectionInfo(
                1L, "CLICKHOUSE", "localhost", 8123, "default?ssl=false", "wbdata", "wbdata123", Map.of())))
                .isInstanceOf(DataSourceException.class);
    }

    @Test
    void dialectMetadataProvidesClickHouseKeywordsFunctionsAndTypes() {
        ClickHouseDataSourcePlugin plugin = new ClickHouseDataSourcePlugin();
        var dialect = plugin.getDialectMetadata();

        assertThat(dialect.keywords()).contains("SELECT", "PREWHERE", "ARRAY JOIN", "FINAL");
        assertThat(dialect.dataTypes()).contains("Int64", "String", "DateTime64", "LowCardinality");
        assertThat(dialect.functions())
                .isNotEmpty()
                .allSatisfy(fn -> {
                    assertThat(fn.name()).isNotBlank();
                    assertThat(fn.signature()).isNotBlank();
                    assertThat(fn.description()).isNotBlank();
                })
                .anySatisfy(fn -> assertThat(fn.name()).isEqualTo("uniqExact"));
    }

    @Test
    void getTableDdlQueriesShowCreateTable() {
        ClickHouseDataSourcePlugin plugin = new ClickHouseDataSourcePlugin();
        List<String> executedSql = new ArrayList<>();
        AbstractJdbcDataSourcePlugin.setConnectionSupplier((info, jdbcUrl, driver, loader) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (sp, sm, sa) -> switch (sm.getName()) {
                        case "executeQuery" -> {
                            executedSql.add((String) sa[0]);
                            final boolean[] nextCalled = {false};
                            yield (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (rp, rm, ra) -> switch (rm.getName()) {
                                case "next" -> {
                                    boolean has = !nextCalled[0];
                                    nextCalled[0] = true;
                                    yield has;
                                }
                                case "getString" -> "CREATE TABLE default.events (`id` UInt64) ENGINE = MergeTree ORDER BY id";
                                default -> null;
                            });
                        }
                        default -> null;
                    });
                    default -> null;
                }));

        String ddl = plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "CLICKHOUSE", "localhost", 8123, "default", "wbdata", "wbdata123", Map.of()), "default", "events");

        assertThat(executedSql).containsExactly("SHOW CREATE TABLE `default`.`events`");
        assertThat(ddl).contains("ENGINE = MergeTree");
    }

    @Test
    void getDatabasesQueriesSystemDatabasesAndPrioritizesConfiguredDatabase() {
        ClickHouseDataSourcePlugin plugin = new ClickHouseDataSourcePlugin();
        List<String> executedSql = new ArrayList<>();
        List<String> rows = List.of("default", "retail_dw", "system");
        AbstractJdbcDataSourcePlugin.setConnectionSupplier((info, jdbcUrl, driver, loader) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (sp, sm, sa) -> switch (sm.getName()) {
                        case "executeQuery" -> {
                            executedSql.add((String) sa[0]);
                            final int[] idx = {-1};
                            yield (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (rp, rm, ra) -> switch (rm.getName()) {
                                case "next" -> ++idx[0] < rows.size();
                                case "getString" -> rows.get(idx[0]);
                                default -> null;
                            });
                        }
                        default -> null;
                    });
                    default -> null;
                }));

        List<String> databases = plugin.getDatabases(new DataSourceConnectionInfo(
                1L, "CLICKHOUSE", "localhost", 8123, "retail_dw", "wbdata", "wbdata123", Map.of()));

        assertThat(executedSql).containsExactly("SELECT name FROM system.databases ORDER BY name");
        assertThat(databases).containsExactly("retail_dw", "default", "system");
    }
}
