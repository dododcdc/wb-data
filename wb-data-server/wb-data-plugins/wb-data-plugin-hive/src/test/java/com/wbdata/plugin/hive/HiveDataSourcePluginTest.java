package com.wbdata.plugin.hive;

import com.wbdata.plugin.api.DataSourceConnectionInfo;
import com.wbdata.plugin.api.DataSourceException;
import com.wbdata.plugin.api.TableDetail;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HiveDataSourcePluginTest {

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
}
