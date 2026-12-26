package com.wbdata.sql;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class QuerySqlInspectorTest {

    @ParameterizedTest
    @ValueSource(strings = {"MYSQL", "POSTGRESQL", "CLICKHOUSE", "HIVE", "HIVE_SQL"})
    void allowsSingleDdlAndDmlAcrossDialects(String dialect) {
        QuerySqlInspector.Inspection drop = QuerySqlInspector.inspect("DROP TABLE IF EXISTS tmp_orders;", dialect);
        assertThat(drop.singleStatement()).isTrue();
        assertThat(drop.leadingKeyword()).isEqualTo("DROP");
        assertThat(drop.ddlStatement()).isTrue();
        assertThat(drop.readOnlyQuery()).isFalse();
        assertThat(drop.sessionMutating()).isFalse();

        QuerySqlInspector.Inspection delete = QuerySqlInspector.inspect("DELETE FROM orders WHERE id = 1", dialect);
        assertThat(delete.singleStatement()).isTrue();
        assertThat(delete.leadingKeyword()).isEqualTo("DELETE");
        assertThat(delete.ddlStatement()).isFalse();
        assertThat(delete.readOnlyQuery()).isFalse();

        QuerySqlInspector.Inspection truncate = QuerySqlInspector.inspect("TRUNCATE TABLE orders", dialect);
        assertThat(truncate.singleStatement()).isTrue();
        assertThat(truncate.ddlStatement()).isTrue();
        assertThat(truncate.readOnlyQuery()).isFalse();

        QuerySqlInspector.Inspection alter = QuerySqlInspector.inspect("ALTER TABLE orders ADD COLUMN flag INT", dialect);
        assertThat(alter.singleStatement()).isTrue();
        assertThat(alter.ddlStatement()).isTrue();
        assertThat(alter.readOnlyQuery()).isFalse();
    }

    @Test
    void rejectsMultiStatementsWhileAllowingSemicolonsInStringsAndComments() {
        assertThat(QuerySqlInspector.inspect("SELECT 1; DROP TABLE users;", "POSTGRESQL").singleStatement()).isFalse();
        assertThat(QuerySqlInspector.inspect("SELECT 1; SELECT 2", "MYSQL").singleStatement()).isFalse();

        QuerySqlInspector.Inspection withLiteralAndComments = QuerySqlInspector.inspect(
                "-- header; ignored\n/* block; ignored */\nSELECT 'a;b' AS txt FROM orders;",
                "MYSQL");
        assertThat(withLiteralAndComments.singleStatement()).isTrue();
        assertThat(withLiteralAndComments.readOnlyQuery()).isTrue();
        assertThat(withLiteralAndComments.leadingKeyword()).isEqualTo("SELECT");
    }

    @Test
    void allowsReadOnlyQueriesAndBlocksWritableCtesOrOutfile() {
        assertThat(QuerySqlInspector.inspect("WITH cte AS (SELECT id FROM orders) SELECT * FROM cte", "POSTGRESQL").readOnlyQuery())
                .isTrue();
        assertThat(QuerySqlInspector.inspect("(SELECT 1) UNION (SELECT 2)", "MYSQL").readOnlyQuery())
                .isTrue();
        assertThat(QuerySqlInspector.inspect("SHOW CREATE TABLE orders", "MYSQL").readOnlyQuery())
                .isTrue();
        assertThat(QuerySqlInspector.inspect("EXPLAIN SELECT * FROM orders", "CLICKHOUSE").readOnlyQuery())
                .isTrue();
        assertThat(QuerySqlInspector.inspect("DESCRIBE orders", "HIVE").readOnlyQuery())
                .isTrue();

        assertThat(QuerySqlInspector.inspect("WITH d AS (DELETE FROM orders RETURNING *) SELECT * FROM d", "POSTGRESQL").readOnlyQuery())
                .isFalse();
        assertThat(QuerySqlInspector.inspect("SELECT * INTO OUTFILE '/tmp/out.csv' FROM orders", "MYSQL").readOnlyQuery())
                .isFalse();
    }

    @Test
    void detectsSessionMutatingStatements() {
        assertThat(QuerySqlInspector.inspect("USE analytics_db;", "MYSQL").sessionMutating()).isTrue();
        assertThat(QuerySqlInspector.inspect("SET search_path TO public;", "POSTGRESQL").sessionMutating()).isTrue();
        assertThat(QuerySqlInspector.inspect("BEGIN;", "POSTGRESQL").sessionMutating()).isTrue();
        assertThat(QuerySqlInspector.inspect("CREATE TEMPORARY TABLE tmp_ids (id INT);", "MYSQL"))
                .satisfies(info -> {
                    assertThat(info.singleStatement()).isTrue();
                    assertThat(info.sessionMutating()).isTrue();
                    assertThat(info.ddlStatement()).isTrue();
                });
    }

    @Test
    void stripsTrailingSemicolonIntoExecutableSqlWhilePreservingInternalSemicolons() {
        QuerySqlInspector.Inspection hiveCreate = QuerySqlInspector.inspect(
                "CREATE TABLE if NOT EXISTS dm_crm.dwd_article_code_all_d (id string) stored as orc ; ",
                "HIVE");
        assertThat(hiveCreate.singleStatement()).isTrue();
        assertThat(hiveCreate.ddlStatement()).isTrue();
        assertThat(hiveCreate.executableSql())
                .isEqualTo("CREATE TABLE if NOT EXISTS dm_crm.dwd_article_code_all_d (id string) stored as orc");

        QuerySqlInspector.Inspection withTrailingComment = QuerySqlInspector.inspect(
                "SELECT 'a;b' AS txt FROM orders; -- trailing comment",
                "MYSQL");
        assertThat(withTrailingComment.singleStatement()).isTrue();
        assertThat(withTrailingComment.executableSql()).isEqualTo("SELECT 'a;b' AS txt FROM orders");

        QuerySqlInspector.Inspection invalidMulti = QuerySqlInspector.inspect(
                "SELECT 1; SELECT 2;",
                "HIVE");
        assertThat(invalidMulti.singleStatement()).isFalse();
        assertThat(invalidMulti.executableSql()).isEmpty();
    }

    @Test
    void detectsHighRiskStatementsAndIgnoresSafeOrNestedWhereOnlyCases() {
        assertThat(QuerySqlInspector.inspect("DROP TABLE IF EXISTS tmp_orders", "MYSQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.DROP);
        assertThat(QuerySqlInspector.inspect("TRUNCATE TABLE orders", "POSTGRESQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.TRUNCATE);
        assertThat(QuerySqlInspector.inspect("DELETE FROM orders", "MYSQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.DELETE_NO_WHERE);
        assertThat(QuerySqlInspector.inspect("UPDATE orders SET status = 'DONE'", "MYSQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.UPDATE_NO_WHERE);
        // Subquery WHERE must not mask a missing top-level WHERE on UPDATE
        assertThat(QuerySqlInspector.inspect(
                "UPDATE orders SET amount = (SELECT max(amount) FROM orders WHERE id = 1)", "MYSQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.UPDATE_NO_WHERE);
        // CTE WHERE must not mask a missing top-level WHERE on DELETE
        assertThat(QuerySqlInspector.inspect(
                "WITH active AS (SELECT id FROM users WHERE enabled = 1) DELETE FROM orders", "POSTGRESQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.DELETE_NO_WHERE);
        // PostgreSQL writable CTE without WHERE inside parentheses
        assertThat(QuerySqlInspector.inspect(
                "WITH d AS (DELETE FROM orders RETURNING *) SELECT * FROM d", "POSTGRESQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.DELETE_NO_WHERE);

        // Safe cases with WHERE, or read-only/comments/string literals
        assertThat(QuerySqlInspector.inspect("DELETE FROM orders WHERE id = 1", "MYSQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect("UPDATE orders SET status = 'DONE' WHERE id = 1", "MYSQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect(
                "WITH d AS (DELETE FROM orders WHERE id = 1 RETURNING *) SELECT * FROM d", "POSTGRESQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect("SELECT 'DROP TABLE orders' AS msg", "MYSQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect("-- DROP TABLE orders\nSELECT 1", "MYSQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect("EXPLAIN DELETE FROM orders", "MYSQL").highRisk()).isFalse();
        // CTE + INSERT ON CONFLICT / ON DUPLICATE KEY / SELECT FOR UPDATE / parenthesized expressions / CTE column list must NOT false-positive
        assertThat(QuerySqlInspector.inspect(
                "WITH c AS (SELECT 1) INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET v = 2", "POSTGRESQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect(
                "WITH c AS (SELECT 1) INSERT INTO t SELECT 1 ON DUPLICATE KEY UPDATE v = 2", "MYSQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect(
                "WITH c AS (SELECT 1) SELECT * FROM t FOR UPDATE", "POSTGRESQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect(
                "WITH c AS (SELECT * FROM t WHERE (delete = 1)) SELECT * FROM c", "MYSQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect(
                "WITH c (update) AS (SELECT 1) SELECT * FROM c", "POSTGRESQL").highRisk()).isFalse();
        assertThat(QuerySqlInspector.inspect(
                "WITH d AS MATERIALIZED (UPDATE orders SET flag = 1 RETURNING *) SELECT * FROM d", "POSTGRESQL").highRiskKind())
                .isEqualTo(QuerySqlInspector.HighRiskKind.UPDATE_NO_WHERE);
        assertThat(QuerySqlInspector.inspect(
                "WITH c1 AS (SELECT 1), c2 AS (SELECT 2) UPDATE orders SET x = 1 WHERE id = 1", "POSTGRESQL").highRisk()).isFalse();
    }
}
