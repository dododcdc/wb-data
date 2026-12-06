package com.wbdata.query.service.impl;

import com.wbdata.datasource.entity.DataSource;
import com.wbdata.datasource.plugin.DataSourceConnectionInfoFactory;
import com.wbdata.datasource.plugin.DataSourcePluginRegistry;
import com.wbdata.datasource.service.DataSourceService;
import com.wbdata.plugin.api.DataSourcePlugin;
import com.wbdata.plugin.api.QueryRowHandler;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.mockito.Mockito;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

class QueryExportPropertyTest {

    @Property(tries = 250)
    void csvFormulaNeutralizationPreventsSpreadsheetInjectionIncludingWhitespaceAndNewlines(
            @ForAll("formulaPayloads") String cell) {
        String neutralized = QueryExportServiceImpl.neutralizeCsvFormula(cell);
        String stripped = neutralized.stripLeading();
        if (!stripped.isEmpty()) {
            char first = neutralized.charAt(0);
            assertThat(first).isNotIn('=', '@', '\t', '\r', '\n');
            if (stripped.charAt(0) == '=' || stripped.charAt(0) == '@') {
                assertThat(neutralized).startsWith("'");
            }
        }
    }

    @Property(tries = 200)
    void csvEscapeQuotesAllDelimitersAndNewlinesAndNeutralizesFormulas(
            @ForAll String cell) {
        String escaped = QueryExportServiceImpl.escapeCsv(cell);
        String safe = QueryExportServiceImpl.neutralizeCsvFormula(cell);
        if (safe.contains(",") || safe.contains("\n") || safe.contains("\r") || safe.contains("\"")) {
            assertThat(escaped).startsWith("\"").endsWith("\"");
        } else {
            assertThat(escaped).isEqualTo(safe);
        }
    }

    @Property(tries = 200)
    void xlsxTruncationNeverExceedsExcelLimit(
            @ForAll("longStrings") String text) {
        String truncated = QueryExportServiceImpl.truncateXlsxCellValue(text);
        assertThat(truncated.length()).isLessThanOrEqualTo(32_767);
        if (text.length() <= 32_767) {
            assertThat(truncated).isEqualTo(text);
        } else {
            assertThat(truncated).endsWith("...");
        }
    }

    @Property(tries = 50)
    void disabledDatasourceIsAlwaysRejectedByExecuteAndStreamQuery(
            @ForAll("validReadQueries") String sql) {
        DataSourceService dataSourceService = Mockito.mock(DataSourceService.class);
        DataSourcePluginRegistry registry = Mockito.mock(DataSourcePluginRegistry.class);
        DataSourceConnectionInfoFactory factory = Mockito.mock(DataSourceConnectionInfoFactory.class);
        DataSourcePlugin plugin = Mockito.mock(DataSourcePlugin.class);

        DataSource disabled = new DataSource();
        disabled.setId(77L);
        disabled.setType("MYSQL");
        disabled.setStatus("DISABLED");
        when(dataSourceService.getById(77L)).thenReturn(disabled);
        when(registry.getPlugin("MYSQL")).thenReturn(Optional.of(plugin));

        QueryServiceImpl service = new QueryServiceImpl(dataSourceService, registry, factory);
        assertThatThrownBy(() -> service.executeQuery(77L, sql, "demo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已禁用");
        assertThatThrownBy(() -> service.streamQuery(77L, sql, "demo", 100, Mockito.mock(QueryRowHandler.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已禁用");
    }

    @Provide
    Arbitrary<String> formulaPayloads() {
        return Arbitraries.oneOf(
                Arbitraries.of("=1+1", " =cmd|' /C calc'!A0", "\n=SUM(A1:A2)", "\t+1+1", "\r@SUM(1)", "-2+3", "-123.45", "+42"),
                Arbitraries.strings().ofMinLength(0).ofMaxLength(25)
        );
    }

    @Provide
    Arbitrary<String> longStrings() {
        return Arbitraries.oneOf(
                Arbitraries.strings().ofMinLength(0).ofMaxLength(100),
                Arbitraries.integers().between(32_760, 33_000).map("x"::repeat)
        );
    }

    @Provide
    Arbitrary<String> validReadQueries() {
        return Arbitraries.of("SELECT 1", "SHOW TABLES", "WITH a AS (SELECT 1) SELECT * FROM a");
    }
}
