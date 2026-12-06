package com.wbdata.plugin.mysql;

import com.wbdata.plugin.api.AbstractJdbcDataSourcePlugin;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MySqlDataSourcePluginTest {

    @AfterEach
    void resetSupplier() {
        AbstractJdbcDataSourcePlugin.setConnectionSupplier(null);
    }

    @Test
    void buildJdbcUrlAllowsPublicKeyRetrievalByDefault() {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();

        String jdbcUrl = plugin.buildJdbcUrl(new DataSourceConnectionInfo(
                1L,
                "MYSQL",
                "localhost",
                13306,
                "transfer_demo",
                "root",
                "root",
                Map.of()
        ));

        assertThat(jdbcUrl)
                .isEqualTo("jdbc:mysql://localhost:13306/transfer_demo?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
    }

    @Test
    void buildJdbcUrlUsesAllowedCustomJdbcParamsWhenProvided() {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();

        String jdbcUrl = plugin.buildJdbcUrl(new DataSourceConnectionInfo(
                1L,
                "MYSQL",
                "localhost",
                3306,
                "demo",
                "root",
                "root",
                Map.of("jdbcParams", "useSSL=true&serverTimezone=Asia/Shanghai")
        ));

        assertThat(jdbcUrl)
                .isEqualTo("jdbc:mysql://localhost:3306/demo?useSSL=true&serverTimezone=Asia/Shanghai");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "allowLoadLocalInfile=true",
            "autoDeserialize=true",
            "queryInterceptors=com.evil.Interceptor",
            "useSSL=false&allowLoadLocalInfile=true",
            "?useSSL=false",
            "useSSL=false#evil",
            "useSSL=false;evil=1"
    })
    void rejectsDisallowedOrMalformedJdbcParams(String jdbcParams) {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();
        DataSourceConnectionInfo info = new DataSourceConnectionInfo(
                1L, "MYSQL", "localhost", 3306, "demo", "root", "root", Map.of("jdbcParams", jdbcParams));

        assertThatThrownBy(() -> plugin.validateConnectionInfo(info))
                .isInstanceOf(DataSourceException.class);
    }

    @Test
    void rejectsInjectedHostOrDatabaseName() {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();

        assertThatThrownBy(() -> plugin.validateConnectionInfo(new DataSourceConnectionInfo(
                1L, "MYSQL", "127.0.0.1:3306/db?autoDeserialize=true#", 3306, "demo", "root", "root", Map.of())))
                .isInstanceOf(DataSourceException.class);

        assertThatThrownBy(() -> plugin.validateConnectionInfo(new DataSourceConnectionInfo(
                1L, "MYSQL", "evil.com:9999", 3306, "demo", "root", "root", Map.of())))
                .isInstanceOf(DataSourceException.class);

        assertThatThrownBy(() -> plugin.validateConnectionInfo(new DataSourceConnectionInfo(
                1L, "MYSQL", "localhost", 3306, "demo?autoDeserialize=true", "root", "root", Map.of())))
                .isInstanceOf(DataSourceException.class);
    }

    @Test
    void dialectMetadataProvidesMySqlKeywordsFunctionsAndTypes() {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();
        var dialect = plugin.getDialectMetadata();

        assertThat(dialect.keywords()).contains("SELECT", "ON DUPLICATE KEY UPDATE", "STRAIGHT_JOIN");
        assertThat(dialect.dataTypes()).contains("VARCHAR", "DATETIME", "JSON");
        assertThat(dialect.functions())
                .isNotEmpty()
                .allSatisfy(fn -> {
                    assertThat(fn.name()).isNotBlank();
                    assertThat(fn.signature()).isNotBlank();
                    assertThat(fn.description()).isNotBlank();
                })
                .anySatisfy(fn -> assertThat(fn.name()).isEqualTo("DATE_FORMAT"));
    }

    @Test
    void getTableDdlQueriesShowCreateTableAndRejectsUnsafeIdentifiers() {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();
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
                                case "getString" -> (Integer) ra[0] == 2 ? "CREATE TABLE `orders` (`id` bigint)" : "orders";
                                default -> null;
                            });
                        }
                        default -> null;
                    });
                    default -> null;
                }));

        String ddl = plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "MYSQL", "localhost", 3306, "crm_demo", "root", "root", Map.of()), "crm_demo", "orders");

        assertThat(executedSql).containsExactly("SHOW CREATE TABLE `crm_demo`.`orders`");
        assertThat(ddl).isEqualTo("CREATE TABLE `orders` (`id` bigint)");

        String hyphenatedDdl = plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "MYSQL", "localhost", 3306, "prod-db", "root", "root", Map.of()), "prod-db", "order-items");

        assertThat(executedSql).containsExactly(
                "SHOW CREATE TABLE `crm_demo`.`orders`",
                "SHOW CREATE TABLE `prod-db`.`order-items`");
        assertThat(hyphenatedDdl).isEqualTo("CREATE TABLE `orders` (`id` bigint)");

        assertThatThrownBy(() -> plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "MYSQL", "localhost", 3306, "crm_demo", "root", "root", Map.of()), "crm_demo", "orders; DROP TABLE x"))
                .isInstanceOf(DataSourceException.class);
        assertThatThrownBy(() -> plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "MYSQL", "localhost", 3306, "crm_demo", "root", "root", Map.of()), "crm_demo", "orders`x"))
                .isInstanceOf(DataSourceException.class);
    }

    @Test
    void streamQueryConfiguresForwardOnlyStreamingFetchSizeAndRestoresCatalog() {
        MySqlDataSourcePlugin plugin = new MySqlDataSourcePlugin();
        List<Integer> fetchSizes = new ArrayList<>();
        List<String> catalogs = new ArrayList<>();
        final String[] currentCatalog = {"crm_demo"};
        AbstractJdbcDataSourcePlugin.setConnectionSupplier((info, jdbcUrl, driver, loader) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> switch (m.getName()) {
                    case "getCatalog" -> currentCatalog[0];
                    case "setCatalog" -> {
                        currentCatalog[0] = (String) a[0];
                        catalogs.add((String) a[0]);
                        yield null;
                    }
                    case "createStatement" -> (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (sp, sm, sa) -> switch (sm.getName()) {
                        case "setFetchSize" -> {
                            fetchSizes.add((Integer) sa[0]);
                            yield null;
                        }
                        case "execute" -> {
                            currentCatalog[0] = "other_db";
                            yield false;
                        }
                        default -> null;
                    });
                    default -> null;
                }));

        plugin.streamQuery(
                new com.wbdata.plugin.api.QueryRequest(
                        new DataSourceConnectionInfo(1L, "MYSQL", "localhost", 3306, "crm_demo", "root", "root", Map.of()),
                        "SELECT 1",
                        100,
                        null
                ),
                new com.wbdata.plugin.api.QueryRowHandler() {
                    @Override
                    public void onColumns(List<com.wbdata.plugin.api.ColumnMetadata> columns) {
                    }

                    @Override
                    public void onRow(List<Object> values) {
                    }
                });

        assertThat(fetchSizes).containsExactly(Integer.MIN_VALUE);
        assertThat(currentCatalog[0]).isEqualTo("crm_demo");
        assertThat(catalogs).contains("crm_demo");
    }
}
