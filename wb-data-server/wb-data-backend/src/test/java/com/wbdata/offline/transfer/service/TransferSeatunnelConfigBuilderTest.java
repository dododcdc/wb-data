package com.wbdata.offline.transfer.service;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.offline.config.OfflineTransferProperties;
import com.wbdata.offline.transfer.dto.TransferConfig;
import com.wbdata.offline.transfer.dto.TransferEndpointConfig;
import com.wbdata.offline.transfer.dto.TransferFieldMapping;
import com.wbdata.offline.transfer.dto.TransferMappingKind;
import com.wbdata.offline.transfer.dto.TransferPartitionMapping;
import com.wbdata.offline.transfer.dto.TransferWriteMode;
import com.wbdata.plugin.api.ColumnMetadata;
import com.wbdata.plugin.api.PartitionColumnMetadata;
import com.wbdata.plugin.api.TableDetail;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class TransferSeatunnelConfigBuilderTest {

    private final TransferSeatunnelConfigBuilder builder = new TransferSeatunnelConfigBuilder(new OfflineTransferProperties());

    @Test
    void rendersMysqlToMysqlAppendConfig() {
        assertThat(builder.build(input("MYSQL", "MYSQL", TransferWriteMode.APPEND, List.of(), false)))
                .isEqualTo("""
                        env {
                          parallelism = 1
                          job.mode = \"BATCH\"
                        }
                        source {
                          Jdbc {
                            url = \"jdbc:mysql://source-db:3306/sales\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"source_user\"
                            password = \"source-password\"
                            query = \"select `id` as `order_id`, `amount` as `amount` from `orders` where status = 'paid'\"
                          }
                        }
                        sink {
                          Jdbc {
                            plugin_name = \"Jdbc\"
                            url = \"jdbc:mysql://target-db:3306/warehouse\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"target_user\"
                            password = \"target-password\"
                            database = \"warehouse\"
                            table = \"dwd_orders\"
                            generate_sink_sql = true
                            schema_save_mode = \"ERROR_WHEN_SCHEMA_NOT_EXIST\"
                            data_save_mode = \"APPEND_DATA\"
                          }
                        }
                        """);
    }

    @Test
    void rendersMysqlToMysqlOverwriteTableConfig() {
        assertThat(builder.build(input("MYSQL", "MYSQL", TransferWriteMode.OVERWRITE_TABLE, List.of(), false)))
                .isEqualTo("""
                        env {
                          parallelism = 1
                          job.mode = \"BATCH\"
                        }
                        source {
                          Jdbc {
                            url = \"jdbc:mysql://source-db:3306/sales\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"source_user\"
                            password = \"source-password\"
                            query = \"select `id` as `order_id`, `amount` as `amount` from `orders` where status = 'paid'\"
                          }
                        }
                        sink {
                          Jdbc {
                            plugin_name = \"Jdbc\"
                            url = \"jdbc:mysql://target-db:3306/warehouse\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"target_user\"
                            password = \"target-password\"
                            database = \"warehouse\"
                            table = \"dwd_orders\"
                            generate_sink_sql = true
                            schema_save_mode = \"ERROR_WHEN_SCHEMA_NOT_EXIST\"
                            data_save_mode = \"DROP_DATA\"
                          }
                        }
                        """);
    }

    @Test
    void rendersMysqlToHiveStaticPartitionOverwriteConfig() {
        assertThat(builder.build(input("MYSQL", "HIVE", TransferWriteMode.OVERWRITE_PARTITION,
                List.of(new TransferPartitionMapping("dt", TransferMappingKind.STATIC_VALUE, null, null, "2026-07-19")), true)))
                .isEqualTo("""
                        env {
                          parallelism = 1
                          job.mode = \"BATCH\"
                        }
                        source {
                          Jdbc {
                            url = \"jdbc:mysql://source-db:3306/sales\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"source_user\"
                            password = \"source-password\"
                            query = \"select `id` as `order_id`, `amount` as `amount`, CONVERT(X'323032362d30372d3139' USING utf8mb4) as `dt` from `orders` where status = 'paid'\"
                          }
                        }
                        sink {
                          Hive {
                            table_name = \"warehouse.dwd_orders\"
                            partition_by = [\"dt\"]
                            metastore_uri = \"thrift://test-metastore:9083\"
                            data_save_mode = \"DROP_DATA\"
                          }
                        }
                        """);
    }

    @Test
    void rendersMysqlToHiveDynamicPartitionOverwriteConfig() {
        assertThat(builder.build(input("MYSQL", "HIVE", TransferWriteMode.OVERWRITE_PARTITION,
                List.of(new TransferPartitionMapping("dt", TransferMappingKind.SOURCE_FIELD, "order_day", null, null)), true)))
                .isEqualTo("""
                        env {
                          parallelism = 1
                          job.mode = \"BATCH\"
                        }
                        source {
                          Jdbc {
                            url = \"jdbc:mysql://source-db:3306/sales\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"source_user\"
                            password = \"source-password\"
                            query = \"select `id` as `order_id`, `amount` as `amount`, `order_day` as `dt` from `orders` where status = 'paid'\"
                          }
                        }
                        sink {
                          Hive {
                            table_name = \"warehouse.dwd_orders\"
                            partition_by = [\"dt\"]
                            metastore_uri = \"thrift://test-metastore:9083\"
                            data_save_mode = \"DROP_DATA\"
                          }
                        }
                        """);
    }

    @Test
    void rendersHiveToMysqlAppendConfig() {
        assertThat(builder.build(input("HIVE", "MYSQL", TransferWriteMode.APPEND, List.of(), false)))
                .isEqualTo("""
                        env {
                          parallelism = 1
                          job.mode = \"BATCH\"
                        }
                        source {
                          Jdbc {
                            url = \"jdbc:hive2://source-db:10000/sales\"
                            driver = \"org.apache.hive.jdbc.HiveDriver\"
                            user = \"source_user\"
                            password = \"source-password\"
                            query = \"select `id` as `order_id`, `amount` as `amount` from `orders` where status = 'paid'\"
                          }
                        }
                        sink {
                          Jdbc {
                            plugin_name = \"Jdbc\"
                            url = \"jdbc:mysql://target-db:3306/warehouse\"
                            driver = \"com.mysql.cj.jdbc.Driver\"
                            user = \"target_user\"
                            password = \"target-password\"
                            database = \"warehouse\"
                            table = \"dwd_orders\"
                            generate_sink_sql = true
                            schema_save_mode = \"ERROR_WHEN_SCHEMA_NOT_EXIST\"
                            data_save_mode = \"APPEND_DATA\"
                          }
                        }
                        """);
    }

    @Test
    void rewritesLoopbackJdbcHostsForDockerRuntime() {
        OfflineTransferProperties properties = new OfflineTransferProperties();
        properties.setContainerHostRewrite("host.docker.internal");
        TransferSeatunnelConfigBuilder rewritingBuilder = new TransferSeatunnelConfigBuilder(properties);
        assertThat(rewritingBuilder.build(input(
                new TransferEndpointConfig(1L, "MYSQL", "sales", "orders", "status = 'paid'", null, null, null),
                new TransferEndpointConfig(2L, "MYSQL", "warehouse", "dwd_orders", null, TransferWriteMode.APPEND, null, null),
                dataSource("MYSQL", "localhost", "source_default", "source_user", "source-password"),
                dataSource("MYSQL", "127.0.0.1", "target_default", "target_user", "target-password"),
                false
        ))).contains(
                "url = \"jdbc:mysql://host.docker.internal:3306/sales\"",
                "url = \"jdbc:mysql://host.docker.internal:3306/warehouse\""
        );
    }

    @Test
    void keepsLoopbackJdbcHostsLiteralWhenRewriteDisabled() {
        assertThat(builder.build(input(
                new TransferEndpointConfig(1L, "MYSQL", "sales", "orders", "status = 'paid'", null, null, null),
                new TransferEndpointConfig(2L, "MYSQL", "warehouse", "dwd_orders", null, TransferWriteMode.APPEND, null, null),
                dataSource("MYSQL", "localhost", "source_default", "source_user", "source-password"),
                dataSource("MYSQL", "127.0.0.1", "target_default", "target_user", "target-password"),
                false
        ))).contains(
                "url = \"jdbc:mysql://localhost:3306/sales\"",
                "url = \"jdbc:mysql://127.0.0.1:3306/warehouse\""
        );
    }

    @Test
    void rejectsHivePartitionMappingNotPresentInTargetMetadata() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> builder.build(input("MYSQL", "HIVE", TransferWriteMode.APPEND,
                        List.of(new TransferPartitionMapping("configured_dt", TransferMappingKind.STATIC_VALUE,
                                null, null, "2026-07-19")), false)))
                .withMessage("Partition mapping does not match Hive target: configured_dt");
    }

    @Test
    void rendersInputParametersIntoFieldAndPartitionValuesWithoutEmbeddingRawText() {
        TransferRenderInput base = input("MYSQL", "HIVE", TransferWriteMode.OVERWRITE_PARTITION,
                List.of(new TransferPartitionMapping("dt", TransferMappingKind.STATIC_VALUE, null, null, "^[day]")), true);
        TransferConfig config = new TransferConfig(base.transferConfig().source(), base.transferConfig().target(),
                List.of(new TransferFieldMapping("order_id", TransferMappingKind.STATIC_VALUE, null, null, "prefix-^[value]"),
                        new TransferFieldMapping("amount", TransferMappingKind.SOURCE_FIELD, "amount", null, null)), base.transferConfig().partitions());
        String rendered = builder.build(new TransferRenderInput(config, base.sourceDataSource(), base.targetDataSource(),
                base.sourceTableDetail(), base.targetTableDetail(), Map.of("day", "2026-07-19", "value", "中文'")));

        assertThat(rendered).contains("CONVERT(X'7072656669782de4b8ade6968727' USING utf8mb4) as `order_id`",
                        "CONVERT(X'323032362d30372d3139' USING utf8mb4) as `dt`")
                .doesNotContain("^[day]", "^[value]", "中文'");
    }

    @Test
    void rejectsJdbcUrlInjectionViaTransferDatabaseOrHostAndEscapesNewlinesInHocon() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> builder.build(input(
                        new TransferEndpointConfig(1L, "MYSQL", "sales?allowMultiQueries=true&useSSL=false", "orders",
                                "status = 'paid'", null, null, null),
                        new TransferEndpointConfig(2L, "MYSQL", "warehouse", "dwd_orders",
                                null, TransferWriteMode.APPEND, null, null),
                        dataSource("MYSQL", "source-db", "source_default", "source_user", "source-password"),
                        dataSource("MYSQL", "target-db", "target_default", "target_user", "target-password"),
                        false
                )))
                .withMessageContaining("Database name contains invalid characters");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> builder.build(input(
                        new TransferEndpointConfig(1L, "MYSQL", "sales", "orders",
                                "status = 'paid'", null, null, null),
                        new TransferEndpointConfig(2L, "MYSQL", "warehouse", "dwd_orders",
                                null, TransferWriteMode.APPEND, null, null),
                        dataSource("MYSQL", "evil.com:9999", "source_default", "source_user", "source-password"),
                        dataSource("MYSQL", "target-db", "target_default", "target_user", "target-password"),
                        false
                )))
                .withMessageContaining("host contains invalid characters");

        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var violations = factory.getValidator().validate(new TransferEndpointConfig(
                    1L, "MYSQL", "sales?allowMultiQueries=true", "orders", null, null, null, null));
            assertThat(violations).isNotEmpty();
        }

        String escaped = builder.build(input(
                new TransferEndpointConfig(1L, "MYSQL", "sales", "orders",
                        "status = 'paid'\nAND amount > 0", null, null, null),
                new TransferEndpointConfig(2L, "MYSQL", "warehouse", "dwd_orders",
                        null, TransferWriteMode.APPEND, null, null),
                dataSource("MYSQL", "source-db", "source_default", "source_user", "pw\nline2\"quote"),
                dataSource("MYSQL", "target-db", "target_default", "target_user", "target-password"),
                false
        ));
        assertThat(escaped).contains("password = \"pw\\nline2\\\"quote\"")
                .contains("where status = 'paid'\\nAND amount > 0\"");
    }

    @Test
    void qualifiesPostgresSinkTableWithDefaultOrConfiguredSchemaAndQuotesSchemaQualifiedPostgresSource() {
        DataSource ckSource = dataSource("CLICKHOUSE", "ck-host", "retail_dw", "wbdata", "secret");
        ckSource.setPort(8123);
        DataSource pgTarget = dataSource("POSTGRESQL", "pg-host", "retail_mart", "wbdata", "secret");
        pgTarget.setPort(5432);

        String defaultPublic = builder.build(input(
                new TransferEndpointConfig(1L, "CLICKHOUSE", "retail_dw", "dws_sales", null, null, null, null),
                new TransferEndpointConfig(2L, "POSTGRESQL", "retail_mart", "ads_daily_sales_report",
                        null, TransferWriteMode.APPEND, null, null),
                ckSource, pgTarget, false
        ));
        assertThat(defaultPublic).contains(
                "database = \"retail_mart\"",
                "table = \"public.ads_daily_sales_report\""
        );

        pgTarget.setConnectionParams(Map.of("jdbcParams", "sslmode=disable&currentSchema=mart,public"));
        String customCurrentSchema = builder.build(input(
                new TransferEndpointConfig(1L, "CLICKHOUSE", "retail_dw", "dws_sales", null, null, null, null),
                new TransferEndpointConfig(2L, "POSTGRESQL", "retail_mart", "ads_daily_sales_report",
                        null, TransferWriteMode.APPEND, null, null),
                ckSource, pgTarget, false
        ));
        assertThat(customCurrentSchema).contains("table = \"mart.ads_daily_sales_report\"");

        String explicitSchema = builder.build(input(
                new TransferEndpointConfig(2L, "POSTGRESQL", "retail_mart", "analytics.orders_src", null, null, null, null),
                new TransferEndpointConfig(2L, "POSTGRESQL", "retail_mart", "analytics.ads_daily_sales_report",
                        null, TransferWriteMode.APPEND, null, null),
                pgTarget, pgTarget, false
        ));
        assertThat(explicitSchema).contains(
                "from \\\"analytics\\\".\\\"orders_src\\\"",
                "table = \"analytics.ads_daily_sales_report\""
        );
    }

    private TransferRenderInput input(String sourceType,
                                      String targetType,
                                      TransferWriteMode writeMode,
                                      List<TransferPartitionMapping> partitions,
                                      boolean partitioned) {
        TransferConfig config = new TransferConfig(
                new TransferEndpointConfig(1L, sourceType, "sales", "orders", "status = 'paid'", null, null, null),
                new TransferEndpointConfig(2L, targetType, "warehouse", "dwd_orders", null, writeMode, null, null),
                List.of(
                        new TransferFieldMapping("order_id", TransferMappingKind.SOURCE_FIELD, "id", null, null),
                        new TransferFieldMapping("amount", TransferMappingKind.SOURCE_FIELD, "amount", null, null)),
                partitions);
        return new TransferRenderInput(config, dataSource(sourceType, "source-db", "source_default", "source_user", "source-password"),
                dataSource(targetType, "target-db", "target_default", "target_user", "target-password"),
                new TableDetail(List.of(column("id"), column("amount"), column("order_day")), List.of(), false),
                new TableDetail(List.of(column("order_id"), column("amount")),
                        partitioned ? List.of(new PartitionColumnMetadata("dt", "string", "")) : List.of(), partitioned), Map.of());
    }

    private TransferRenderInput input(TransferEndpointConfig source,
                                      TransferEndpointConfig target,
                                      DataSource sourceDataSource,
                                      DataSource targetDataSource,
                                      boolean partitioned) {
        TransferConfig config = new TransferConfig(
                source,
                target,
                List.of(
                        new TransferFieldMapping("order_id", TransferMappingKind.SOURCE_FIELD, "id", null, null),
                        new TransferFieldMapping("amount", TransferMappingKind.SOURCE_FIELD, "amount", null, null)),
                List.of());
        return new TransferRenderInput(config, sourceDataSource, targetDataSource,
                new TableDetail(List.of(column("id"), column("amount")), List.of(), false),
                new TableDetail(List.of(column("order_id"), column("amount")),
                        partitioned ? List.of(new PartitionColumnMetadata("dt", "string", "")) : List.of(), partitioned), Map.of());
    }

    private DataSource dataSource(String type, String host, String database, String username, String password) {
        DataSource dataSource = new DataSource();
        dataSource.setType(type);
        dataSource.setHost(host);
        dataSource.setPort("HIVE".equals(type) ? 10000 : 3306);
        dataSource.setDatabaseName(database);
        if ("HIVE".equals(type)) {
            dataSource.setConnectionParams(Map.of("metastoreUri", "thrift://test-metastore:9083"));
        }
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        return dataSource;
    }

    private ColumnMetadata column(String name) {
        return new ColumnMetadata(name, "bigint", 0, false, "", false);
    }
}
