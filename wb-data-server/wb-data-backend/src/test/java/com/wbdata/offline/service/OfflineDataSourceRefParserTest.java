package com.wbdata.offline.service;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class OfflineDataSourceRefParserTest {

    @Test
    void extractsUniqueDataSourceIdsAndTransferPathsFromFlowYaml() {
        String yaml = """
                id: ods_order_pay_sync
                namespace: wb-group-1
                tasks:
                  - id: extract_orders
                    type: io.kestra.plugin.jdbc.mysql.Query
                    description: |
                      同步订单
                      [wbdata-meta] dataSourceId=101;dataSourceType=MYSQL;nodeKind=SQL
                    dataSourceId: 101
                  - id: load_ck
                    type: io.kestra.plugin.jdbc.clickhouse.Query
                    description: |
                      [wbdata-meta] dataSourceId=102;dataSourceType=CLICKHOUSE;nodeKind=SQL
                  - id: transfer_orders
                    type: io.kestra.plugin.scripts.shell.Commands
                    description: |
                      [wbdata-meta] nodeKind=TRANSFER;transferConfigPath=./transfers/ods_order_pay_sync/transfer_orders.transfer.json
                """;

        Set<Long> dsIds = OfflineDataSourceRefParser.extractDataSourceIdsFromFlowYaml(yaml);
        Set<String> transferPaths = OfflineDataSourceRefParser.extractTransferConfigPathsFromFlowYaml(yaml);

        assertThat(dsIds).containsExactly(101L, 102L);
        assertThat(transferPaths).containsExactly("transfers/ods_order_pay_sync/transfer_orders.transfer.json");
    }

    @Test
    void extractsUniqueDataSourceIdsFromTransferJson() {
        String json = """
                {
                  "schemaVersion": 1,
                  "groupId": 1,
                  "flowPath": "_flows/ods/flow.yaml",
                  "taskId": "transfer_1",
                  "source": {
                    "dataSourceId": 101,
                    "dataSourceType": "MYSQL"
                  },
                  "target": {
                    "dataSourceId": 103,
                    "dataSourceType": "HIVE"
                  }
                }
                """;

        assertThat(OfflineDataSourceRefParser.extractDataSourceIdsFromTransferJson(json))
                .containsExactly(101L, 103L);
        assertThat(OfflineDataSourceRefParser.extractDataSourceIdsFromFlowYaml(null)).isEmpty();
        assertThat(OfflineDataSourceRefParser.extractDataSourceIdsFromTransferJson(" ")).isEmpty();
    }
}
