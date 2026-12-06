package com.wbdata.plugin.hive;

import com.wbdata.plugin.api.AbstractJdbcDataSourcePlugin;
import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourceException;
import com.wbdata.plugin.api.QueryRequest;
import com.wbdata.plugin.api.QueryResult;
import com.wbdata.plugin.api.TableDetail;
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

class HiveDataSourcePluginTest {

    @AfterEach
    void resetSupplier() {
        AbstractJdbcDataSourcePlugin.setConnectionSupplier(null);
    }

    @Test
    void buildJdbcUrlValidatesHostAndDatabaseName() {
        HiveDataSourcePlugin plugin = new HiveDataSourcePlugin();

        assertThat(plugin.buildJdbcUrl(new DataSourceConnectionInfo(
                1L, "HIVE", "hive.internal", 10000, "analytics", "hive", "", Map.of())))
                .isEqualTo("jdbc:hive2://hive.internal:10000/analytics");

        assertThatThrownBy(() -> plugin.validateConnectionInfo(new DataSourceConnectionInfo(
                1L, "HIVE", "hive.internal", 10000, "default;initFile=/etc/passwd", "hive", "", Map.of())))
                .isInstanceOf(DataSourceException.class);
    }

    @Test
    void descriptorExposesHiveMetastoreUriConnectionParam() {
        HiveDataSourcePlugin plugin = new HiveDataSourcePlugin();

        assertThat(plugin.descriptor().fields())
                .anySatisfy(field -> {
                    assertThat(field.key()).isEqualTo("metastoreUri");
                    assertThat(field.section()).isEqualTo("connectionParams");
                    assertThat(field.label()).isEqualTo("Hive Metastore URI");
                    assertThat(field.placeholder()).isEqualTo("thrift://host.docker.internal:9083");
                    assertThat(field.required()).isFalse();
                });
    }

    @Test
    void parseTableDetailSeparatesHivePartitionColumns() {
        TableDetail detail = HiveDataSourcePlugin.parseTableDetail(List.of(
                List.of("order_id", "bigint", ""),
                List.of("amount", "decimal(10,2)", ""),
                List.of("# Partition Information", "", ""),
                List.of("# col_name", "data_type", "comment"),
                List.of("dayno", "string", "business day"),
                List.of("# Detailed Table Information", "", "")
        ));

        assertThat(detail.columns()).extracting(column -> column.name()).containsExactly("order_id", "amount");
        assertThat(detail.partitionColumns()).extracting(column -> column.name()).containsExactly("dayno");
        assertThat(detail.partitioned()).isTrue();
    }

    @Test
    void parseTableDetailStopsBeforeDetailedInformationForNonPartitionedTable() {
        TableDetail detail = HiveDataSourcePlugin.parseTableDetail(List.of(
                List.of("order_id", "bigint", ""),
                List.of("amount", "decimal(10,2)", ""),
                List.of("# Detailed Table Information", "", ""),
                List.of("Database:", "analytics", ""),
                List.of("Owner:", "hive", ""),
                List.of("Table Parameters:", "", ""),
                List.of("transient_lastDdlTime", "1710000000", "")
        ));

        assertThat(detail.columns()).extracting(column -> column.name()).containsExactly("order_id", "amount");
        assertThat(detail.partitionColumns()).isEmpty();
        assertThat(detail.partitioned()).isFalse();
    }

    @Test
    void dialectMetadataProvidesHiveKeywordsFunctionsAndTypes() {
        HiveDataSourcePlugin plugin = new HiveDataSourcePlugin();
        var dialect = plugin.getDialectMetadata();

        assertThat(dialect.keywords()).contains("SELECT", "INSERT OVERWRITE TABLE", "LATERAL VIEW");
        assertThat(dialect.dataTypes()).contains("STRING", "BIGINT", "ARRAY", "MAP");
        assertThat(dialect.functions())
                .isNotEmpty()
                .allSatisfy(fn -> {
                    assertThat(fn.name()).isNotBlank();
                    assertThat(fn.signature()).isNotBlank();
                    assertThat(fn.description()).isNotBlank();
                })
                .anySatisfy(fn -> assertThat(fn.name()).isEqualTo("GET_JSON_OBJECT"));
    }

    @Test
    void getTableDdlJoinsShowCreateTableLines() {
        HiveDataSourcePlugin plugin = new HiveDataSourcePlugin();
        List<String> executedSql = new ArrayList<>();
        List<String> ddlLines = List.of("CREATE TABLE `ods.orders`(", "  `id` bigint)");
        AbstractJdbcDataSourcePlugin.setConnectionSupplier((info, jdbcUrl, driver, loader) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (sp, sm, sa) -> switch (sm.getName()) {
                        case "executeQuery" -> {
                            executedSql.add((String) sa[0]);
                            final int[] idx = {-1};
                            yield (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (rp, rm, ra) -> switch (rm.getName()) {
                                case "next" -> ++idx[0] < ddlLines.size();
                                case "getString" -> ddlLines.get(idx[0]);
                                default -> null;
                            });
                        }
                        default -> null;
                    });
                    default -> null;
                }));

        String ddl = plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "HIVE", "hive.internal", 10000, "default", "hive", "", Map.of()), "ods", "orders");

        assertThat(executedSql).containsExactly("SHOW CREATE TABLE `ods`.`orders`");
        assertThat(ddl).isEqualTo("CREATE TABLE `ods.orders`(\n  `id` bigint)");

        String hyphenatedDdl = plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "HIVE", "hive.internal", 10000, "default", "hive", "", Map.of()), "ods-prod", "order-items");

        assertThat(executedSql).containsExactly(
                "SHOW CREATE TABLE `ods`.`orders`",
                "SHOW CREATE TABLE `ods-prod`.`order-items`");
        assertThat(hyphenatedDdl).isEqualTo("CREATE TABLE `ods.orders`(\n  `id` bigint)");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> plugin.getTableDdl(new DataSourceConnectionInfo(
                1L, "HIVE", "hive.internal", 10000, "default", "hive", "", Map.of()), "ods", "orders; DROP TABLE x"))
                .isInstanceOf(com.wbdata.plugin.api.DataSourceException.class);
    }

    @Test
    void executeQueryStripsTrailingSemicolonForHiveJdbc() {
        HiveDataSourcePlugin plugin = new HiveDataSourcePlugin();
        List<String> executedSql = new ArrayList<>();
        AbstractJdbcDataSourcePlugin.setConnectionSupplier((info, jdbcUrl, driver, loader) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (sp, sm, sa) -> switch (sm.getName()) {
                        case "execute" -> {
                            executedSql.add((String) sa[0]);
                            yield false;
                        }
                        case "getUpdateCount" -> 0;
                        default -> null;
                    });
                    default -> null;
                }));

        QueryResult result = plugin.executeQuery(new QueryRequest(
                new DataSourceConnectionInfo(1L, "HIVE", "hive.internal", 10000, "dm_crm", "hive", "", Map.of()),
                "CREATE TABLE if NOT EXISTS dm_crm.dwd_article_code_all_d (id string) stored as orc ; ",
                500,
                null
        ));

        assertThat(executedSql).containsExactly("CREATE TABLE if NOT EXISTS dm_crm.dwd_article_code_all_d (id string) stored as orc");
        assertThat(result.message()).isEqualTo("Affected rows: 0");
    }

    @Test
    void prepareQuerySqlStripsMultipleTrailingSemicolonsAndValidatesFallbackDatabase() {
        HiveDataSourcePlugin plugin = new HiveDataSourcePlugin();
        List<String> executedSql = new ArrayList<>();
        AbstractJdbcDataSourcePlugin.setConnectionSupplier((info, jdbcUrl, driver, loader) ->
                (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (sp, sm, sa) -> switch (sm.getName()) {
                        case "execute" -> {
                            executedSql.add((String) sa[0]);
                            yield false;
                        }
                        case "getUpdateCount" -> 0;
                        default -> null;
                    });
                    default -> null;
                }));

        plugin.executeQuery(new QueryRequest(
                new DataSourceConnectionInfo(1L, "HIVE", "hive.internal", 10000, "dm_crm", "hive", "", Map.of()),
                "SELECT 1 ; ; ",
                500,
                null
        ));
        assertThat(executedSql).containsExactly("SELECT 1");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> plugin.getTables(
                new DataSourceConnectionInfo(1L, "HIVE", "hive.internal", 10000, "dm_crm; DROP TABLE x", "hive", "", Map.of()),
                null, null, 1, 20))
                .isInstanceOf(com.wbdata.plugin.api.DataSourceException.class);
    }
}
