package io.wbdata.kestra.jdbc;

import io.kestra.core.runners.RunContext;
import io.wbdata.kestra.jdbc.JdbcMultiStatementSupport.SqlDialect;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcMultiStatementSupportTest {

    @Test
    void splitsIdempotentDeleteAndInsertIgnoringTrailingSemicolonAndComments() {
        String sql = """
                -- clear today's slice
                ALTER TABLE retail_dw.dws_city_category_sales
                DELETE WHERE biz_date = ^[biz_date] SETTINGS mutations_sync = 1;

                /* insert fresh aggregation */
                INSERT INTO retail_dw.dws_city_category_sales
                SELECT biz_date, city, 'a;b' AS note
                FROM retail_dw.dwd_order_detail
                WHERE biz_date = ^[biz_date];
                -- trailing comment only
                """;

        List<String> statements = JdbcMultiStatementSupport.splitStatements(sql, SqlDialect.CLICKHOUSE);
        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).contains("ALTER TABLE retail_dw.dws_city_category_sales");
        assertThat(statements.get(1)).contains("INSERT INTO retail_dw.dws_city_category_sales")
                .contains("'a;b'");
    }

    @Test
    void preservesPostgresDollarQuotedBlocksAndStandardConformingBackslashStrings() {
        String sql = """
                SELECT 'C:\\';
                DELETE FROM public.ads_report WHERE biz_date = ^[biz_date];
                DO $$ BEGIN PERFORM 1; END $$;
                """;

        List<String> statements = JdbcMultiStatementSupport.splitStatements(sql, SqlDialect.POSTGRESQL);
        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).isEqualTo("SELECT 'C:\\'");
        assertThat(statements.get(2)).isEqualTo("DO $$ BEGIN PERFORM 1; END $$");
    }

    @Test
    void returnsSingleStatementForSingleSelectWithTrailingSemicolon() {
        List<String> statements = JdbcMultiStatementSupport.splitStatements("SELECT 1;\n", SqlDialect.MYSQL);
        assertThat(statements).containsExactly("SELECT 1");
    }

    @Test
    void executeMultiStatementCommitsTransactionAndFallsBackFromGetLargeUpdateCount() throws Exception {
        RunContext runContext = mock(RunContext.class);
        when(runContext.logger()).thenReturn(NOPLogger.NOP_LOGGER);
        Connection connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);

        List<String> preparedSqls = new ArrayList<>();
        PreparedStatement ps1 = mock(PreparedStatement.class);
        when(ps1.execute()).thenReturn(false);
        when(ps1.getLargeUpdateCount()).thenThrow(new SQLFeatureNotSupportedException("not supported"));
        when(ps1.getUpdateCount()).thenReturn(3);

        PreparedStatement ps2 = mock(PreparedStatement.class);
        when(ps2.execute()).thenReturn(false);
        when(ps2.getLargeUpdateCount()).thenReturn(5L);

        when(connection.prepareStatement(anyString())).thenAnswer(inv -> {
            preparedSqls.add(inv.getArgument(0));
            return preparedSqls.size() == 1 ? ps1 : ps2;
        });

        var output = JdbcMultiStatementSupport.executeMultiStatement(
                runContext,
                List.of("DELETE FROM t WHERE dt = ^[dt]", "INSERT INTO t VALUES (^[dt])"),
                Map.of("dt", "2026-12-31"),
                SqlDialect.POSTGRESQL,
                ctx -> connection,
                null,
                Connection::prepareStatement
        );

        assertThat(output.getRowsAffected()).isEqualTo(8L);
        verify(connection).setAutoCommit(false);
        verify(connection).commit();
        verify(connection).setAutoCommit(true);
        verify(connection, never()).rollback();
    }

    @Test
    void executeMultiStatementRollsBackTransactionalDialectWhenSecondStatementFails() throws Exception {
        RunContext runContext = mock(RunContext.class);
        when(runContext.logger()).thenReturn(NOPLogger.NOP_LOGGER);
        Connection connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);

        PreparedStatement ps1 = mock(PreparedStatement.class);
        when(ps1.execute()).thenReturn(false);
        when(ps1.getLargeUpdateCount()).thenReturn(2L);

        PreparedStatement ps2 = mock(PreparedStatement.class);
        when(ps2.execute()).thenThrow(new SQLException("duplicate key"));

        final int[] count = {0};
        when(connection.prepareStatement(anyString())).thenAnswer(inv -> (++count[0] == 1) ? ps1 : ps2);

        assertThatThrownBy(() -> JdbcMultiStatementSupport.executeMultiStatement(
                runContext,
                List.of("DELETE FROM t", "INSERT INTO t VALUES (1)"),
                Map.of(),
                SqlDialect.MYSQL,
                ctx -> connection,
                null,
                Connection::prepareStatement
        )).isInstanceOf(SQLException.class).hasMessageContaining("duplicate key");

        verify(connection).setAutoCommit(false);
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection).setAutoCommit(true);
    }
}
