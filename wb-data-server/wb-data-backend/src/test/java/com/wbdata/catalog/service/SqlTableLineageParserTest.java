package com.wbdata.catalog.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SqlTableLineageParserTest {

    @Test
    void extractsReadAndWriteTablesIgnoringCommentsStringsAndCtes() {
        String sql = """
                -- Insert into fake_comment_tbl from fake_source
                USE dwd_db;
                WITH active_orders AS (
                    SELECT o.id, o.user_id, EXTRACT(YEAR FROM o.created_at) AS yr
                    FROM ods_db.`ods_orders` o
                    LEFT JOIN dim_users u ON o.user_id = u.id
                    WHERE o.note <> 'FROM fake_literal_tbl JOIN another_fake'
                ),
                enriched AS (
                    SELECT * FROM active_orders
                )
                INSERT OVERWRITE TABLE `dwd_orders_d`
                SELECT * FROM enriched
                INNER JOIN dwd_db.dim_region r ON enriched.id = r.id;
                """;

        SqlTableLineageParser.LineageResult result = SqlTableLineageParser.parse(sql, "default_db");

        assertThat(result.writeTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("dwd_db.dwd_orders_d");

        assertThat(result.readTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactlyInAnyOrder(
                        "ods_db.ods_orders",
                        "dwd_db.dim_users",
                        "dwd_db.dim_region"
                );
    }

    @Test
    void handlesCreateTableAsSelectDeleteAndMultiTableFrom() {
        String sql = """
                DELETE FROM ads_db.ads_daily_kpi WHERE dt = '${bizdate}';
                CREATE TABLE IF NOT EXISTS ads_db.ads_daily_kpi AS
                SELECT a.id, b.amount
                FROM dws_db.dws_order_agg a, dws_db.dws_refund_agg b
                WHERE a.id = b.id;
                """;

        SqlTableLineageParser.LineageResult result = SqlTableLineageParser.parse(sql, "fallback_db");

        assertThat(result.writeTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("ads_db.ads_daily_kpi");
        assertThat(result.readTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactlyInAnyOrder("dws_db.dws_order_agg", "dws_db.dws_refund_agg");
    }

    @Test
    void infersStandardWarehouseLayersFromTablePrefix() {
        assertThat(SqlTableLineageParser.inferLayer("ods_crm_orders")).isEqualTo("ODS");
        assertThat(SqlTableLineageParser.inferLayer("dwd_orders_d")).isEqualTo("DWD");
        assertThat(SqlTableLineageParser.inferLayer("dws_sales_summary")).isEqualTo("DWS");
        assertThat(SqlTableLineageParser.inferLayer("ads_kpi_daily")).isEqualTo("ADS");
        assertThat(SqlTableLineageParser.inferLayer("dim_customer")).isEqualTo("DIM");
        assertThat(SqlTableLineageParser.inferLayer("tmp_dedup_stage")).isEqualTo("TMP");
        assertThat(SqlTableLineageParser.inferLayer("orders_raw")).isEqualTo("OTHER");
    }

    @Test
    void separatesMultiStatementLineageAndHandlesTempTablesPgMaterializedCteAndDeleteAlias() {
        String sql = """
                CREATE TEMPORARY TABLE tmp_stage AS
                SELECT id FROM ods_a;
                WITH base AS MATERIALIZED (
                    SELECT payload #>> '{k}' AS val FROM ods_db.base
                )
                INSERT INTO dwd_b SELECT val FROM base;
                DELETE t FROM dwd_c t WHERE t.id = 1;
                """;

        SqlTableLineageParser.LineageResult result = SqlTableLineageParser.parse(sql, "public", "POSTGRESQL");

        assertThat(result.statements()).hasSize(3);
        // Statement 1: ods_a -> tmp_stage
        assertThat(result.statements().get(0).readTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("public.ods_a");
        assertThat(result.statements().get(0).writeTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("public.tmp_stage");

        // Statement 2: explicit ods_db.base NOT dropped as CTE, unqualified base IS dropped -> dwd_b
        assertThat(result.statements().get(1).readTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("ods_db.base");
        assertThat(result.statements().get(1).writeTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("public.dwd_b");

        // Statement 3: MySQL-style DELETE alias FROM classified as write, not read
        assertThat(result.statements().get(2).writeTables())
                .extracting(SqlTableLineageParser.TableRef::normalizedKey)
                .containsExactly("public.dwd_c");
        assertThat(result.statements().get(2).readTables()).isEmpty();
    }
}
